/*
 * Copyright 2017-2026 original authors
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
package io.micronaut.discovery.consul.discovery;

import io.micronaut.context.annotation.Requires;
import io.micronaut.context.event.ApplicationEventPublisher;
import io.micronaut.core.annotation.Internal;
import io.micronaut.discovery.ServiceInstance;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.consul.ConsulServiceInstance;
import io.micronaut.discovery.consul.client.v1.ConsistencyMode;
import io.micronaut.discovery.consul.client.v1.ConsulCheck;
import io.micronaut.discovery.consul.client.v1.ConsulHealthEntry;
import io.micronaut.discovery.consul.client.v1.ConsulServiceEntry;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.client.exceptions.ReadTimeoutException;
import io.micronaut.scheduling.TaskExecutors;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Keeps the instances of each looked up Consul service up to date with a blocking query on
 * {@code /v1/health/service/{service}} and serves {@link io.micronaut.discovery.DiscoveryClient#getInstances(String)}
 * from that cache. A service is watched from its first lookup until the application context is closed, or until it has
 * not been looked up for {@link ConsulServiceWatchConfiguration#getIdleTimeout()}.
 *
 * <p>While the watch of a service has no result yet the lookup waits for the first query, which is bounded by the read
 * timeout of the Consul client; while the watch is failing
 * lookups query Consul directly. A {@link ServiceInstancesChangedEvent} is published when the instances change.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
@Singleton
@Requires(beans = ConsulServiceWatchConfiguration.class)
public final class ConsulServiceInstanceWatcher {

    private static final Logger LOG = LoggerFactory.getLogger(ConsulServiceInstanceWatcher.class);
    private static final Duration DEFAULT_INITIAL_QUERY_TIMEOUT = Duration.ofSeconds(10);
    // Consul indexes are always greater than zero, see nextIndex
    private static final long NO_INDEX = 0;

    private final ConsulServiceWatchClient client;
    private final ConsulConfiguration consulConfiguration;
    private final ConsulServiceWatchConfiguration watchConfiguration;
    private final ApplicationEventPublisher<ServiceInstancesChangedEvent> eventPublisher;
    private final Scheduler scheduler;
    private final Duration initialQueryTimeout;
    private final Map<String, ServiceWatch> watches = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * @param client              The blocking query client
     * @param consulConfiguration The Consul configuration
     * @param watchConfiguration  The watch configuration
     * @param eventPublisher      The publisher of change events
     * @param executor            The executor that handles query results and publishes events
     */
    ConsulServiceInstanceWatcher(ConsulServiceWatchClient client,
                                 ConsulConfiguration consulConfiguration,
                                 ConsulServiceWatchConfiguration watchConfiguration,
                                 ApplicationEventPublisher<ServiceInstancesChangedEvent> eventPublisher,
                                 @Named(TaskExecutors.BLOCKING) Executor executor) {
        this.client = client;
        this.consulConfiguration = consulConfiguration;
        this.watchConfiguration = watchConfiguration;
        this.eventPublisher = eventPublisher;
        this.scheduler = Schedulers.fromExecutor(executor);
        this.initialQueryTimeout = consulConfiguration.getReadTimeout().orElse(DEFAULT_INITIAL_QUERY_TIMEOUT);
    }

    /**
     * Returns the instances of a service from the watch, starting the watch on the first lookup.
     *
     * @param serviceId   The hyphenated service ID
     * @param directQuery Queries Consul directly, used while the watch is failing
     * @return The instances
     */
    public Publisher<List<ServiceInstance>> getInstances(String serviceId, Supplier<Publisher<List<ServiceInstance>>> directQuery) {
        // the watch is looked up on each subscription: a lookup subscribed to after the idle eviction of the watch it
        // would have read starts a new watch rather than serving the last snapshot of the stopped one
        return Mono.defer(() -> lookup(serviceId, directQuery));
    }

    private Mono<List<ServiceInstance>> lookup(String serviceId, Supplier<Publisher<List<ServiceInstance>>> directQuery) {
        if (closed) {
            return Mono.from(directQuery.get());
        }
        // refreshing the access time is atomic with the idle eviction of the watch, see ServiceWatch#evictIfIdle, so a
        // lookup either keeps the watch alive or starts a new one
        ServiceWatch watch = watches.compute(serviceId, (id, existing) -> {
            ServiceWatch current = existing != null ? existing : new ServiceWatch(id);
            current.lastAccess = System.nanoTime();
            return current;
        });
        watch.start();
        if (closed) {
            stop(watch);
            return Mono.from(directQuery.get());
        }
        if (watch.failing) {
            return Mono.from(directQuery.get());
        }
        List<ServiceInstance> instances = watch.instances();
        if (instances != null) {
            return Mono.just(instances);
        }
        return Mono.fromFuture(watch.firstResult, true)
            .timeout(initialQueryTimeout)
            .then(Mono.defer(() -> {
                List<ServiceInstance> first = watch.failing ? null : watch.instances();
                return first != null ? Mono.just(first) : Mono.from(directQuery.get());
            }))
            .onErrorResume(e -> Mono.from(directQuery.get()));
    }

    /**
     * @return The IDs of the watched services
     */
    public Set<String> getWatchedServiceIds() {
        return Collections.unmodifiableSet(watches.keySet());
    }

    /**
     * @param serviceId The hyphenated service ID
     * @return Whether lookups of the service are served from a healthy watch
     */
    public boolean isWatching(String serviceId) {
        ServiceWatch watch = watches.get(serviceId);
        return watch != null && watch.instances() != null && !watch.failing;
    }

    /**
     * Stops every watch.
     */
    @PreDestroy
    public void close() {
        closed = true;
        for (ServiceWatch watch : watches.values()) {
            stop(watch);
        }
        watches.clear();
    }

    private void stop(ServiceWatch watch) {
        LOG.debug("Stopping the watch of service {}", watch.serviceId);
        watch.dispose();
        watch.firstResult.completeExceptionally(new IllegalStateException("The watch of service " + watch.serviceId + " is stopped"));
    }

    /**
     * Applies the index rules of https://developer.hashicorp.com/consul/api-docs/features/blocking#implementation-details.
     * The returned index is always greater than zero, or {@link #NO_INDEX} to query without an index.
     */
    private static long nextIndex(long current, @Nullable String header) {
        if (header == null) {
            return NO_INDEX;
        }
        long next;
        try {
            next = Long.parseLong(header.trim());
        } catch (NumberFormatException _) {
            return NO_INDEX;
        }
        if (next <= 0) {
            return 1L;
        }
        if (current != NO_INDEX && next < current) {
            return NO_INDEX;
        }
        return next;
    }

    /**
     * The delay before the next query of a watch that failed: the retry delay, doubled for each failure after the first
     * until it reaches the maximum. It is doubled with the precision of the durations, so that a delay below a
     * millisecond still backs off, and as many times as needed, so that the smallest delay still reaches the maximum.
     *
     * @param retry  The retry delay
     * @param max    The maximum retry delay
     * @param errors The number of consecutive failures
     * @return The delay before the next query
     */
    static Duration retryDelay(Duration retry, Duration max, int errors) {
        Duration delay = retry;
        for (int i = errors - 1; i > 0 && delay.isPositive() && delay.compareTo(max) < 0; i--) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(max) < 0 ? delay : max;
    }

    /**
     * The state of the watch of a service. Query results are handled one at a time on the scheduler, while lookups
     * read the state from the caller threads: the instances and their states are published together as an immutable
     * {@link Snapshot}.
     */
    private final class ServiceWatch {
        final String serviceId;
        // signals the first result, which lookups then read from the snapshot: it carries no instances so that it does
        // not keep them reachable after they change
        final CompletableFuture<@Nullable Void> firstResult = new CompletableFuture<>();
        final AtomicReference<@Nullable Snapshot> snapshot = new AtomicReference<>();
        final AtomicLong index = new AtomicLong(NO_INDEX);
        final AtomicInteger errors = new AtomicInteger();
        volatile boolean failing;
        volatile boolean disposed;
        volatile long lastAccess = System.nanoTime();
        // guarded by this
        private @Nullable Disposable subscription;
        private boolean started;

        ServiceWatch(String serviceId) {
            this.serviceId = serviceId;
        }

        @Nullable List<ServiceInstance> instances() {
            Snapshot current = snapshot.get();
            return current != null ? current.instances() : null;
        }

        synchronized void start() {
            if (started || disposed) {
                return;
            }
            started = true;
            LOG.debug("Watching the instances of service {}", serviceId);
            subscription = poll().repeat(() -> !disposed).subscribe();
        }

        private Mono<Void> poll() {
            return Mono.defer(() -> {
                if (evictIfIdle()) {
                    LOG.debug("Service {} has not been looked up for {}, no longer watching it", serviceId,
                        watchConfiguration.getIdleTimeout().orElse(null));
                    stop(this);
                    return Mono.empty();
                }
                Duration delay = nextDelay();
                Mono<HttpResponse<List<ConsulHealthEntry>>> query = Mono.defer(this::query);
                if (index.get() == NO_INDEX) {
                    // an index-less query returns at once, bound it like a regular lookup
                    query = query.timeout(initialQueryTimeout);
                }
                if (!delay.isZero()) {
                    query = Mono.delay(delay).then(query);
                }
                return query
                    // the Reactor HTTP client completes empty on a 404
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException(
                        "Consul returned no response for the instances of service " + serviceId)))
                    .flatMap(this::requireSuccess)
                    .publishOn(scheduler)
                    .doOnNext(this::onResponse)
                    .onErrorResume(e -> {
                        onError(e);
                        return Mono.empty();
                    })
                    .then();
            });
        }

        /**
         * Removes the watch if it is idle, atomically with the lookups that refresh its access time.
         *
         * @return Whether the watch was removed
         */
        private boolean evictIfIdle() {
            Duration idleTimeout = watchConfiguration.getIdleTimeout().orElse(null);
            if (idleTimeout == null) {
                return false;
            }
            boolean[] evicted = new boolean[1];
            watches.computeIfPresent(serviceId, (id, current) -> {
                if (current == this && System.nanoTime() - lastAccess > idleTimeout.toNanos()) {
                    evicted[0] = true;
                    return null;
                }
                return current;
            });
            return evicted[0];
        }

        private Mono<HttpResponse<List<ConsulHealthEntry>>> requireSuccess(HttpResponse<List<ConsulHealthEntry>> response) {
            // with consul.client.exception-on-error-status=false an error status reaches here instead of failing the query
            int code = response.code();
            if (code < 200 || code >= 300) {
                return Mono.error(new IllegalStateException(
                    "Consul returned status " + code + " for the instances of service " + serviceId));
            }
            // a response without a body says nothing about the instances, unlike an empty list
            if (response.getBody().isEmpty()) {
                return Mono.error(new IllegalStateException(
                    "Consul returned no body for the instances of service " + serviceId));
            }
            return Mono.just(response);
        }

        private Mono<HttpResponse<List<ConsulHealthEntry>>> query() {
            ConsulConfiguration.ConsulDiscoveryConfiguration discovery = consulConfiguration.getDiscovery();
            List<String> tags = discovery.resolveQueryTags(serviceId);
            String filter = discovery.resolveFilter(serviceId).orElse(null);
            ConsistencyMode mode = discovery.getConsistencyMode();
            long current = index.get();
            Long queryIndex = current == NO_INDEX ? null : current;
            LOG.trace("Querying the instances of service {} with index {}", serviceId, queryIndex);
            return client.watchHealthService(
                serviceId,
                discovery.isPassing() ? Boolean.TRUE : null,
                tags == null || tags.isEmpty() ? null : tags,
                discovery.getDatacenters().get(serviceId),
                filter == null || filter.isEmpty() ? null : filter,
                mode == ConsistencyMode.CONSISTENT ? Boolean.TRUE : null,
                mode == ConsistencyMode.STALE ? Boolean.TRUE : null,
                queryIndex,
                queryIndex == null ? null : watchConfiguration.getWait().toMillis() + "ms"
            );
        }

        private void onResponse(HttpResponse<List<ConsulHealthEntry>> response) {
            if (disposed) {
                return;
            }
            String header = response.getHeaders().get(ConsulServiceWatchClient.HEADER_CONSUL_INDEX);
            index.updateAndGet(current -> nextIndex(current, header));
            List<ConsulHealthEntry> entries = response.getBody().orElseThrow();
            String scheme = consulConfiguration.getDiscovery().getSchemes().getOrDefault(serviceId, "http");
            List<ServiceInstance> newInstances = new ArrayList<>(entries.size());
            Set<InstanceState> newStates = new HashSet<>();
            for (ConsulHealthEntry entry : entries) {
                newInstances.add(new ConsulServiceInstance(entry, scheme));
                newStates.add(InstanceState.of(entry));
            }
            Snapshot latest = new Snapshot(List.copyOf(newInstances), Set.copyOf(newStates));
            List<ServiceInstance> instances = latest.instances();

            Snapshot previousSnapshot = snapshot.getAndSet(latest);
            List<ServiceInstance> previous = previousSnapshot != null ? previousSnapshot.instances() : null;
            boolean changed = previousSnapshot != null && !latest.states().equals(previousSnapshot.states());
            if (failing) {
                LOG.info("The watch of service {} recovered", serviceId);
            }
            failing = false;
            errors.set(0);
            firstResult.complete(null);

            if (changed) {
                LOG.debug("The instances of service {} changed", serviceId);
                try {
                    eventPublisher.publishEvent(new ServiceInstancesChangedEvent(serviceId, previous, instances));
                } catch (Exception e) {
                    LOG.error("Error publishing the change of the instances of service {}", serviceId, e);
                }
            } else {
                LOG.trace("The instances of service {} did not change", serviceId);
            }
        }

        private void onError(Throwable e) {
            if (disposed) {
                return;
            }
            // the read timeout exceeds the blocking query wait plus the jitter Consul adds, so an unchanged query
            // returns before it: a timeout means Consul is unresponsive and the cache can no longer be trusted
            if (e instanceof ReadTimeoutException) {
                LOG.debug("Blocking query of service {} timed out", serviceId);
            }
            errors.incrementAndGet();
            if (!failing) {
                LOG.warn("Watching service {} failed, querying Consul directly until the watch recovers: {}", serviceId, e.getMessage());
                LOG.debug("Watch failure of service {}", serviceId, e);
            }
            failing = true;
            // query without an index next, which returns at once, so the cache is trusted again as soon as Consul answers
            // instead of after a blocking query that may wait for a change
            index.set(NO_INDEX);
            firstResult.completeExceptionally(e);
        }

        synchronized void dispose() {
            disposed = true;
            Disposable current = subscription;
            if (current != null) {
                current.dispose();
            }
        }

        Duration nextDelay() {
            if (failing) {
                return retryDelay(watchConfiguration.getRetryDelay(), watchConfiguration.getMaxRetryDelay(), errors.get());
            }
            if (snapshot.get() == null && index.get() == NO_INDEX) {
                return Duration.ZERO;
            }
            return watchConfiguration.getDelay();
        }
    }

    /**
     * The result of the last query of a service.
     *
     * @param instances The instances, immutable
     * @param states    The parts of the instances whose change triggers an event, immutable
     */
    private record Snapshot(List<ServiceInstance> instances, Set<InstanceState> states) {
    }

    /**
     * The parts of an instance whose change triggers a {@link ServiceInstancesChangedEvent}: the output of checks
     * is ignored.
     *
     * @param id      The service instance ID
     * @param node    The node name
     * @param address The address of the instance
     * @param port    The port of the instance
     * @param tags     The tags of the instance
     * @param metadata The metadata of the instance as {@link ConsulServiceInstance#getMetadata()} exposes it
     * @param checks   The status of each check
     */
    private record InstanceState(@Nullable String id,
                                 @Nullable String node,
                                 @Nullable String address,
                                 @Nullable Integer port,
                                 @Nullable List<String> tags,
                                 Map<String, String> metadata,
                                 Map<String, String> checks) {

        static InstanceState of(ConsulHealthEntry entry) {
            ConsulServiceEntry service = entry.service();
            Map<String, String> checks = new TreeMap<>();
            if (entry.checks() != null) {
                for (ConsulCheck check : entry.checks()) {
                    checks.put(check.getId() + '/' + check.getName(), check.getStatus());
                }
            }
            String address = service != null ? service.address() : null;
            if (address == null && entry.node() != null) {
                address = entry.node().address();
            }
            return new InstanceState(
                service != null ? service.id() : null,
                entry.node() != null ? entry.node().node() : null,
                address,
                service != null ? service.port() : null,
                service != null ? service.tags() : null,
                metadata(entry),
                checks
            );
        }

        /**
         * The metadata of an instance with the precedence of {@link ConsulServiceInstance#getMetadata()}: the metadata
         * of the node, overridden by the {@code key=value} tags, overridden by the metadata of the service. A change
         * that an override hides is no change for the callers.
         */
        private static Map<String, String> metadata(ConsulHealthEntry entry) {
            Map<String, String> metadata = new HashMap<>();
            if (entry.node() != null && entry.node().nodeMetadata() != null) {
                metadata.putAll(entry.node().nodeMetadata());
            }
            ConsulServiceEntry service = entry.service();
            if (service != null && service.tags() != null) {
                for (String tag : service.tags()) {
                    int i = tag.indexOf('=');
                    if (i > -1) {
                        metadata.put(tag.substring(0, i), tag.substring(i + 1));
                    }
                }
            }
            if (service != null && service.meta() != null) {
                metadata.putAll(service.meta());
            }
            return metadata;
        }
    }
}
