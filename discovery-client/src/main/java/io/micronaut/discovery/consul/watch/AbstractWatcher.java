/*
 * Copyright 2017-2020 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.discovery.consul.watch;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.core.annotation.Internal;
import io.micronaut.discovery.consul.client.v1.KeyValue;
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockingQueriesConfiguration;
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockedQueriesConsulClient;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.client.exceptions.ReadTimeoutException;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Schedulers;

/**
 * @param <V> The type of KeyValue to watch
 * @author LE GALL Benoît
 * @since 4.6.0
 */
@Internal
abstract sealed class AbstractWatcher<V> implements Watcher permits ConfigurationsWatcher, NativeWatcher {

    protected static final Integer NO_INDEX = null;
    private static final Logger LOG = LoggerFactory.getLogger(AbstractWatcher.class);

    protected final BlockedQueriesConsulClient consulClient;
    protected final Map<String, V> kvHolder = new ConcurrentHashMap<>();

    private final List<String> kvPaths;
    private final BlockingQueriesConfiguration blockingQueriesConfiguration;
    private final PropertiesChangeHandler propertiesChangeHandler;
    private final WatchConfiguration watchConfiguration;

    private final Map<String, Disposable> listeners = new ConcurrentHashMap<>();
    // callbacks hold the read lock while they process a value, so stopping waits for them and none publishes after
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    // changed by each stop, so a callback that a listener stopped the watcher from makes no further change
    private final AtomicLong generation = new AtomicLong();
    // held to publish changes and to stop: a listener of the changes of a path that stops the watcher does not wait for
    // the callbacks of the other paths, which publish nothing after it, as they check the generation under this lock
    private final ReentrantLock publicationLock = new ReentrantLock();

    private final Base64.Decoder base64Decoder = Base64.getDecoder();
    // the state of the watch of the current generation, replaced by each stop after the generation changes: a callback
    // that passed its generation check before a listener of another path stopped the watcher writes to the state of
    // the stopped watch, never to the one a restart reads, e.g. the index of its first blocking query
    private final AtomicReference<WatchState<V>> state = new AtomicReference<>(new WatchState<>());
    private volatile boolean started = false;
    private volatile boolean isInit = false;

    AbstractWatcher(final List<String> kvPaths,
                    final BlockedQueriesConsulClient consulClient,
                    final BlockingQueriesConfiguration blockingQueriesConfiguration,
                    final PropertiesChangeHandler propertiesChangeHandler,
                    final WatchConfiguration watchConfiguration) {
        this.kvPaths = kvPaths;
        this.consulClient = consulClient;
        this.blockingQueriesConfiguration = blockingQueriesConfiguration;
        this.propertiesChangeHandler = propertiesChangeHandler;
        this.watchConfiguration = watchConfiguration;
    }

    @Override
    public void start() {
        lifecycleLock.writeLock().lock();
        try {
            if (started) {
                throw new IllegalStateException("Watcher is already started");
            }
            started = true;
        } finally {
            lifecycleLock.writeLock().unlock();
        }

        try {
            LOG.debug("Starting KVs watcher");
            kvPaths.parallelStream()
                .forEach(kvPath -> watchKvPath(kvPath, Mono.delay(blockingQueriesConfiguration.getDelayDuration())));
        } catch (final Exception e) {
            LOG.error("Error watching configurations: {}", e.getMessage(), e);
            stop();
        }
    }

    @Override
    public boolean isWatching() {
        return started && isInit;
    }

    @Override
    public void stop() {
        if (lifecycleLock.getReadHoldCount() > 0) {
            // stopped while processing a value, e.g. by a listener of the published RefreshEvent: waiting for the
            // callbacks to finish would wait for this one
            stopWatching();
            return;
        }
        // the write lock waits for the callbacks processing a value, and a callback that comes after sees that the
        // watcher is stopped, so nothing is published or scheduled once stopped
        lifecycleLock.writeLock().lock();
        try {
            stopWatching();
        } finally {
            lifecycleLock.writeLock().unlock();
        }
    }

    private void stopWatching() {
        publicationLock.lock();
        try {
            if (!started) {
                LOG.warn("You tried to stop an unstarted Watcher");
                return;
            }
            disposeWatches();
        } finally {
            publicationLock.unlock();
        }
    }

    private void disposeWatches() {
        started = false;
        isInit = false;
        generation.incrementAndGet();

        LOG.debug("Stopping KVs watchers");
        listeners.forEach((key, value) -> {
            try {
                LOG.debug("Stopping watch for kvPath={}", key);
                value.dispose();
            } catch (final Exception e) {
                LOG.error("Error stopping configurations watcher for kvPath={}", key, e);
            }
        });
        listeners.clear();
        // replaced after the generation changed, so a callback that reads the new state sees the new generation
        state.set(new WatchState<>());
        kvHolder.clear();
    }

    private void watchKvPath(final String kvPath, final Mono<Long> delayed) {
        // a subscription is registered either before stopping, which disposes it, or not at all
        lifecycleLock.readLock().lock();
        try {
            if (!started) {
                LOG.debug("Watcher is stopped, not watching kvPath={}", kvPath);
                return;
            }

            // the slot is registered before subscribing: a response that comes before subscribe returns registers the
            // next subscription in a slot of its own, which replaces and disposes this one, so the live subscription is
            // always the registered one
            final var slot = Disposables.swap();
            final var previousListener = listeners.put(kvPath, slot);
            if (previousListener != null) {
                previousListener.dispose();
            }

            final long watchGeneration = generation.get();
            slot.update(delayed
                .then(sentWhileWatching(watchValue(kvPath), watchGeneration))
                // the response is processed off the HTTP event loop: processing it may wait for a publication, such
                // as a refresh of the imported configuration that reads it from Consul again
                .publishOn(Schedulers.boundedElastic())
                .subscribe(next -> onNext(kvPath, next, watchGeneration), throwable -> onError(kvPath, throwable, watchGeneration)));
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    /**
     * Subscribes to the blocking query, which sends it, only while the watcher still watches: stopping waits for a
     * subscription in progress, and a query whose delay ends after the watcher stopped is not sent. Disposing the watch
     * alone does not prevent it, as the delay may already have ended.
     *
     * @param request         The blocking query
     * @param watchGeneration The generation of the watch the query belongs to
     * @return The blocking query, or an empty publisher once the watcher stopped
     */
    private Mono<V> sentWhileWatching(final Mono<V> request, final long watchGeneration) {
        return Mono.from(subscriber -> {
            lifecycleLock.readLock().lock();
            try {
                if (started && generation.get() == watchGeneration) {
                    request.subscribe(subscriber);
                } else {
                    Operators.complete(subscriber);
                }
            } finally {
                lifecycleLock.readLock().unlock();
            }
        });
    }

    protected abstract Mono<V> watchValue(String kvPath);

    /**
     * Returns the last value read for the given KV path to compute the index of the next blocking query, or
     * {@code null} when the next query must not block, e.g. after an error, as the Consul index may have been
     * reset if the Consul server has been recreated.
     *
     * @param kvPath The KV path
     * @return The last value read, or {@code null}
     */
    protected final V indexedValue(final String kvPath) {
        final var watchState = state.get();
        if (watchState.resetIndexPaths().contains(kvPath)) {
            return null;
        }
        return watchState.lastReadValues().get(kvPath);
    }

    /**
     * Processes a response of the watch of the given generation, unless the watcher stopped since, also when it was
     * started again: the response of a watch that was replaced must not replace the subscription of the new one.
     */
    private void onNext(final String kvPath, final V next, final long watchGeneration) {
        lifecycleLock.readLock().lock();
        try {
            // the state is read before the generation is checked, so it is the state of that generation
            final var watchState = state.get();
            if (started && generation.get() == watchGeneration) {
                processNext(kvPath, next, watchGeneration, watchState);
            }
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void processNext(final String kvPath, final V next, final long currentGeneration, final WatchState<V> watchState) {
        // reset retry on success
        final var retries = watchState.retryCounts().put(kvPath, 0L);
        if (retries != null && retries > 0) {
            LOG.info("Watching kvPath={} recovered after {} failed attempt(s)", kvPath, retries);
        }
        watchState.resetIndexPaths().remove(kvPath);
        watchState.missingPaths().remove(kvPath);

        // the last value read gives the index of the next blocking query, even if it cannot be parsed
        final var lastRead = watchState.lastReadValues().put(kvPath, next);
        // the last value successfully applied is the reference to compute the changes
        final var applied = kvHolder.get(kvPath);

        if (watchState.refreshPendingPaths().contains(kvPath)) {
            // the refresh of the imported configuration failed: try again, even if the value has not changed
            handleInit(kvPath, next, true, currentGeneration, watchState);
        } else if (applied != null && areEqual(applied, next)) {
            handleNoChange(kvPath);
        } else if (lastRead != null && areEqual(lastRead, next)) {
            // the value that could not be applied has not changed, wait for the next change
            handleNoChange(kvPath);
        } else if (applied == null) {
            handleInit(kvPath, next, watchState.reconcilePaths().contains(kvPath), currentGeneration, watchState);
        } else {
            handleChange(kvPath, next, applied, currentGeneration, watchState);
        }
        if (generation.get() != currentGeneration) {
            // a listener of the published changes stopped the watcher
            return;
        }
        this.isInit = true;

        watchKvPath(kvPath, Mono.delay(blockingQueriesConfiguration.getDelayDuration()));
    }

    protected abstract boolean areEqual(V previous, V next);

    protected abstract Map<String, Object> readValue(V keyValue);

    /**
     * Processes an error of the watch of the given generation, unless the watcher stopped since, also when it was
     * started again.
     */
    private void onError(final String kvPath, final Throwable throwable, final long watchGeneration) {
        lifecycleLock.readLock().lock();
        try {
            // the state is read before the generation is checked, so it is the state of that generation
            final var watchState = state.get();
            if (started && generation.get() == watchGeneration) {
                processError(kvPath, throwable, watchState);
            }
        } finally {
            lifecycleLock.readLock().unlock();
        }
    }

    private void processError(final String kvPath, final Throwable throwable, final WatchState<V> watchState) {
        if (!kvHolder.containsKey(kvPath)) {
            // nothing has been read since the bootstrap, so the first value read must be reconciled with it
            watchState.reconcilePaths().add(kvPath);
        }
        if (isNotFound(throwable)) {
            // Consul is reachable: reset the retries and keep polling the path until it is created
            watchState.retryCounts().put(kvPath, 0L);
            watchState.resetIndexPaths().add(kvPath);
            final var pollDelay = watchConfiguration.getMaxRetryDelay();
            if (watchState.missingPaths().add(kvPath)) {
                LOG.atLevel(watchConfiguration.getKvNotFoundLogLevel())
                    .log("No KV found with kvPath={}, checking again every {}ms", kvPath, pollDelay.toMillis());
            } else {
                LOG.trace("No KV found with kvPath={}", kvPath);
            }
            watchKvPath(kvPath, Mono.delay(pollDelay));
        } else if (throwable instanceof ReadTimeoutException) {
            LOG.warn("Timeout for kvPath={}", kvPath);
            watchKvPath(kvPath, Mono.delay(blockingQueriesConfiguration.getDelayDuration()));
        } else {
            retryAfterError(kvPath, throwable, watchState);
        }
    }

    private void retryAfterError(final String kvPath, final Throwable throwable, final WatchState<V> watchState) {
        final var maxRetries = watchConfiguration.getMaxRetryAttempts();
        final var retry = watchState.retryCounts().merge(kvPath, 1L, Long::sum);
        if (maxRetries < 0 || retry <= maxRetries) {
            final var duration = calculateRetryDelay(retry);
            if (maxRetries < 0) {
                LOG.warn("Error watching kvPath={}, retrying watch (attempt {}) after delay={}ms: {}", kvPath, retry, duration.toMillis(), throwable.getMessage());
            } else {
                LOG.warn("Error watching kvPath={}, retrying watch ({}/{}) after delay={}ms: {}", kvPath, retry, maxRetries, duration.toMillis(), throwable.getMessage());
            }
            // the Consul server may have been recreated with a lower index, so don't block on the next query
            watchState.resetIndexPaths().add(kvPath);
            // Add delay before retrying to avoid hammering the server
            watchKvPath(kvPath, Mono.delay(duration));
        } else {
            LOG.error("Max retry attempts {} reached, stopping watching path={}", maxRetries, kvPath, throwable);
            listeners.remove(kvPath);
        }
    }

    private static boolean isNotFound(final Throwable throwable) {
        return throwable instanceof KvNotFoundException
            || throwable instanceof final HttpClientResponseException e && e.getStatus() == HttpStatus.NOT_FOUND;
    }

    /**
     * Calculates retry delay using exponential backoff with jitter.
     * <p>
     * This implementation prevents thundering herd problems by:
     * <ul>
     *   <li>Using exponential backoff (2^retryAttempt)</li>
     *   <li>Capping the delay at {@link WatchConfiguration#getMaxRetryDelay()}</li>
     *   <li>Adding random jitter (±25%) to spread out retry attempts, without exceeding the maximum delay</li>
     * </ul>
     *
     * @param retryAttempt the current retry attempt number (1-based)
     * @return the calculated delay duration
     */
    final Duration calculateRetryDelay(final long retryAttempt) {
        final long baseDelayMs = watchConfiguration.getRetryDelayMs();
        final long maxDelayMs = watchConfiguration.getMaxRetryDelay().toMillis();

        // Exponential backoff: baseDelay * 2^(retryAttempt - 1), the exponent is bounded to avoid overflows
        final long exponentialDelay = (long) ((double) baseDelayMs * Math.pow(2, (double) Math.min(retryAttempt - 1, 32)));
        final long cappedDelay = Math.min(exponentialDelay, maxDelayMs);

        // Add jitter (±25%) to prevent thundering herd
        final long maxJitter = (long) (cappedDelay * 0.25);
        final long jitter = maxJitter > 0 ? ThreadLocalRandom.current().nextLong(-maxJitter, maxJitter + 1) : 0;

        // the jitter must not exceed the configured maximum delay
        return Duration.ofMillis(Math.clamp(cappedDelay + jitter, 0L, maxDelayMs));
    }

    private void handleInit(final String kvPath, final V next, final boolean reconcile, final long currentGeneration,
                            final WatchState<V> watchState) {
        LOG.debug("Init watcher for kvPath={}", kvPath);
        final Map<String, Object> nextValue;
        try {
            nextValue = readValue(next);
        } catch (final RuntimeException e) {
            logReadFailure(kvPath, e);
            // the configuration loaded at startup is kept: reconcile with it once the value is corrected
            watchState.reconcilePaths().add(kvPath);
            return;
        }
        // after an outage, a missing path or a value that could not be read, the value may have changed since the
        // bootstrap: reconcile it with what has been loaded
        publish(currentGeneration, () -> {
            watchState.refreshPendingPaths().remove(kvPath);
            final var loaded = !reconcile
                || propertiesChangeHandler.reconcile(kvPath, nextValue, () -> onRefreshFailure(kvPath, currentGeneration, watchState));
            if (generation.get() != currentGeneration) {
                return;
            }
            if (!loaded) {
                // no PropertySource was loaded for this path at startup, so there is nothing to refresh
                LOG.info("KV path {} is available, its configuration is loaded when the application restarts", kvPath);
            }
            kvHolder.put(kvPath, next);
            watchState.reconcilePaths().remove(kvPath);
        });
    }

    private void onRefreshFailure(final String kvPath, final long failedGeneration, final WatchState<V> watchState) {
        publish(failedGeneration, () -> {
            LOG.warn("The imported configuration of kvPath={} is refreshed again with its next read", kvPath);
            watchState.refreshPendingPaths().add(kvPath);
        });
    }

    /**
     * Runs a publication unless the watch of the given generation has been stopped. Stopping the watcher waits for the
     * publication to complete, unless a listener of the publication stops it.
     *
     * @param expectedGeneration The generation of the watch the publication comes from
     * @param publication        The publication
     * @return {@code true} if the publication ran
     */
    private boolean publish(final long expectedGeneration, final Runnable publication) {
        publicationLock.lock();
        try {
            if (!started || generation.get() != expectedGeneration) {
                return false;
            }
            publication.run();
            return true;
        } finally {
            publicationLock.unlock();
        }
    }

    /**
     * Binds a task to the current watch: the task returned runs it unless the watcher has been stopped since, even if
     * it has been started again, and stopping the watcher waits for it to complete.
     *
     * @param task The task
     * @return The bound task
     */
    final Runnable bindToWatch(final Runnable task) {
        final long boundGeneration = generation.get();
        return () -> {
            lifecycleLock.readLock().lock();
            try {
                if (!publish(boundGeneration, task)) {
                    LOG.debug("The Consul watch the task was queued from is stopped, the task does not run");
                }
            } finally {
                lifecycleLock.readLock().unlock();
            }
        };
    }

    private static void logReadFailure(final String kvPath, final RuntimeException e) {
        // neither the message nor the stack trace is logged, as a parser error may quote the configuration, which can
        // hold secrets
        LOG.error("Unable to read the configuration of kvPath={} ({}), waiting for its next change", kvPath, e.getClass().getName());
    }

    private void handleNoChange(final String kvPath) {
        LOG.debug("Nothing changed for kvPath={}", kvPath);
    }

    private void handleChange(final String kvPath, final V next, final V previous, final long currentGeneration,
                              final WatchState<V> watchState) {
        LOG.debug("Changes detected for kvPath={}", kvPath);
        final Map<String, Object> previousValue;
        final Map<String, Object> nextValue;
        try {
            previousValue = readValue(previous);
            nextValue = readValue(next);
        } catch (final RuntimeException e) {
            // keep the last applied value, so the changes are computed from it once the configuration is corrected
            logReadFailure(kvPath, e);
            return;
        }

        publish(currentGeneration, () -> {
            // a failed refresh of an imported configuration is attempted again with the next read
            propertiesChangeHandler.handleChanges(kvPath, previousValue, nextValue,
                () -> onRefreshFailure(kvPath, currentGeneration, watchState));
            if (generation.get() == currentGeneration) {
                kvHolder.put(kvPath, next);
            }
        });
    }

    protected final byte[] decodeValue(final KeyValue keyValue) {
        return base64Decoder.decode(keyValue.getValue());
    }

    /**
     * The bookkeeping of the watched KV paths during one generation of the watch.
     *
     * @param retryCounts         The failed attempts of each path since its last successful read
     * @param missingPaths        The paths found missing
     * @param resetIndexPaths     The paths whose next query must not block
     * @param reconcilePaths      The paths whose next value must be reconciled with the loaded configuration
     * @param refreshPendingPaths The paths whose imported configuration must be refreshed again
     * @param lastReadValues      The last value read of each path
     * @param <V>                 The type of KeyValue to watch
     */
    private record WatchState<V>(Map<String, Long> retryCounts,
                                 Set<String> missingPaths,
                                 Set<String> resetIndexPaths,
                                 Set<String> reconcilePaths,
                                 Set<String> refreshPendingPaths,
                                 Map<String, V> lastReadValues) {

        WatchState() {
            this(new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(),
                ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<>());
        }
    }

}
