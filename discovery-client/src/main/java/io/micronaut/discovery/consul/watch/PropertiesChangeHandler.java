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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import io.micronaut.scheduling.TaskExecutors;
import jakarta.inject.Named;
import jakarta.inject.Singleton;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micronaut.context.env.Environment;
import io.micronaut.context.env.PropertySource;
import io.micronaut.context.event.ApplicationEventPublisher;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.Nullable;
import io.micronaut.core.util.CollectionUtils;
import io.micronaut.discovery.consul.client.v1.ConsulClient;
import io.micronaut.runtime.context.scope.refresh.RefreshEvent;

/**
 * Handle properties' configuration changes to be notified into the Micronaut context.
 *
 * @author LE GALL Benoît
 * @since 4.6.0
 */
@Internal
@Singleton
public class PropertiesChangeHandler {

    private static final Logger LOG = LoggerFactory.getLogger(PropertiesChangeHandler.class);

    private final Environment environment;
    private final ApplicationEventPublisher<RefreshEvent> eventPublisher;

    private final Map<String, String> propertySourceNames = new ConcurrentHashMap<>();
    private final WatchConfiguration watchConfiguration;
    private final ExecutorService executorService;
    private final AtomicReference<RefreshScope> refreshScope = new AtomicReference<>(task -> task);

    PropertiesChangeHandler(final Environment environment,
                            final ApplicationEventPublisher<RefreshEvent> eventPublisher, WatchConfiguration watchConfiguration,
                            @Named(TaskExecutors.BLOCKING) ExecutorService executorService) {
        this.environment = environment;
        this.eventPublisher = eventPublisher;
        this.watchConfiguration = watchConfiguration;
        this.executorService = executorService;
    }

    /**
     * Update Micronaut context with properties changes, then notify them.
     *
     * @param kvPath   KV path corresponding to the PropertySource updated
     * @param previous Previous values of the PropertySource
     * @param next     New values of the PropertySource
     */
    void handleChanges(final String kvPath,
                       final Map<String, Object> previous,
                       final Map<String, Object> next) {
        handleChanges(kvPath, previous, next, () -> { });
    }

    /**
     * Update Micronaut context with properties changes, then notify them.
     *
     * @param kvPath           KV path corresponding to the PropertySource updated
     * @param previous         Previous values of the PropertySource
     * @param next             New values of the PropertySource
     * @param onRefreshFailure Called if the refresh of an imported configuration fails, so it can be retried
     */
    void handleChanges(final String kvPath,
                       final Map<String, Object> previous,
                       final Map<String, Object> next,
                       final Runnable onRefreshFailure) {
        try {
            final var copyNext = new LinkedHashMap<>(next);
            final var differences = new HashMap<String, Object>();

            previous.forEach((key, previousValue) -> {
                if (next.containsKey(key)) {
                    final var nextValue = copyNext.remove(key);
                    if (!Objects.deepEquals(previousValue, nextValue)) {
                        // updated properties
                        differences.put(key, previousValue);
                    }
                } else {
                    // deleted properties
                    differences.put(key, previousValue);
                }
            });

            // remaining = added properties -> consider previous values as null
            copyNext.keySet().forEach(key -> differences.put(key, null));

            if (differences.isEmpty()) {
                LOG.debug("No properties differences found for update of kvPath={}", kvPath);
            } else {
                updatePropertySources(kvPath, next);
                if (isImportedPath(kvPath)) {
                    refreshImports(onRefreshFailure);
                } else {
                    publishDifferences(differences);
                }

            }
        } catch (final Exception e) {
            LOG.error("Unable to apply configuration changes", e);
        }
    }

    /**
     * Reconciles the first value read for a KV path after an outage, or once the path exists, with the configuration
     * loaded at startup, which may be stale.
     *
     * @param kvPath           KV path corresponding to the PropertySource
     * @param next             Values read for the KV path
     * @param onRefreshFailure Called if the refresh of an imported configuration fails, so it can be retried
     * @return {@code true} if a configuration had been loaded for the KV path, {@code false} otherwise
     */
    boolean reconcile(final String kvPath, final Map<String, Object> next, final Runnable onRefreshFailure) {
        if (isImportedPath(kvPath)) {
            // the property source of an import is named after its declaration, so let the importer read the path again
            LOG.debug("Refreshing the imported configuration of kvPath={}", kvPath);
            refreshImports(onRefreshFailure);
            return true;
        }
        final var loaded = loadedValues(kvPath);
        if (loaded == null) {
            return false;
        }
        handleChanges(kvPath, loaded, next);
        return true;
    }

    /**
     * Sets the scope the refreshes of imported configuration run in, so that none runs once the watch that queued it is
     * stopped.
     *
     * @param refreshScope The refresh scope
     */
    void setRefreshScope(final RefreshScope refreshScope) {
        this.refreshScope.set(refreshScope);
    }

    private void refreshImports(final Runnable onFailure) {
        try {
            // the refresh is bound to the watch it is queued from, so it does not run if that watch is stopped meanwhile
            executorService.execute(refreshScope.get().bind(() -> refreshImportsNow(onFailure)));
        } catch (final RejectedExecutionException e) {
            // the configuration is not refreshed, so it is attempted again with the next read
            LOG.error("Unable to queue the refresh of the imported configuration ({})", e.getClass().getName());
            onFailure.run();
        }
    }

    private void refreshImportsNow(final Runnable onFailure) {
        try {
            publishDifferences(environment.refreshAndDiff());
        } catch (final Exception e) {
            // neither the message nor the stack trace is logged, as they may quote the imported configuration
            LOG.error("Unable to refresh the imported configuration ({})", e.getClass().getName());
            onFailure.run();
        }
    }

    private boolean isImportedPath(final String kvPath) {
        return watchConfiguration.getImportedPaths().orElse(List.of()).contains(kvPath);
    }

    private @Nullable Map<String, Object> loadedValues(final String kvPath) {
        final var propertySourceName = toPropertySourceName(kvPath);
        for (final var propertySource : environment.getPropertySources()) {
            if (propertySource.getName().equals(propertySourceName)) {
                final var values = new LinkedHashMap<String, Object>();
                propertySource.forEach(key -> values.put(key, propertySource.get(key)));
                return values;
            }
        }
        return null;
    }

    private void updatePropertySources(final String kvPath, final Map<String, Object> newValues) {
        final var propertySourceName = toPropertySourceName(kvPath);
        LOG.debug("Updating context with new configurations for {}", propertySourceName);

        final var updatedPropertySources = new ArrayList<PropertySource>();
        for (final var propertySource : environment.getPropertySources()) {
            if (propertySource.getName().equals(propertySourceName)) {
                // creating a new PropertySource with new values but keeping the order
                updatedPropertySources.add(PropertySource.of(propertySourceName, newValues, propertySource.getOrder()));
            } else {
                updatedPropertySources.add(propertySource);
            }
        }

        updatedPropertySources.stream()
            // /!\ re-setting all the propertySources sorted by Order, to keep precedence
            .sorted(Comparator.comparing(PropertySource::getOrder))
            .forEach(environment::addPropertySource);
    }

    private String toPropertySourceName(final String kvPath) {
        return propertySourceNames.computeIfAbsent(kvPath, PropertiesChangeHandler::resolvePropertySourceName);
    }

    private static String resolvePropertySourceName(final String kvPath) {
        final var propertySourceName = CollectionUtils.last(List.of(kvPath.split("/")));
        final var tokens = propertySourceName.split(",");
        if (tokens.length == 1) {
            return ConsulClient.SERVICE_ID + '-' + propertySourceName;
        }

        final var name = tokens[0];
        final var envName = tokens[1];

        return ConsulClient.SERVICE_ID + '-' + name + '[' + envName + ']';
    }

    private void publishDifferences(final Map<String, Object> changes) {
        if (changes.isEmpty()) {
            return;
        }

        LOG.debug("Configuration has been updated, publishing RefreshEvent.");
        eventPublisher.publishEvent(new RefreshEvent(changes));
    }

    /**
     * The scope the refreshes of imported configuration run in.
     */
    @FunctionalInterface
    interface RefreshScope {

        /**
         * Binds a task to the current watch.
         *
         * @param task The task
         * @return A task that runs the given one unless the watch it is bound to has been stopped
         */
        Runnable bind(Runnable task);
    }
}
