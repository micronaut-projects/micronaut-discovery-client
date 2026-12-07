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

import static io.micronaut.context.env.Environment.DEFAULT_NAME;
import static io.micronaut.discovery.config.ConfigDiscoveryConfiguration.DEFAULT_PATH;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.micronaut.core.annotation.Internal;
import jakarta.inject.Singleton;

import io.micronaut.context.annotation.Factory;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.PropertiesPropertySourceLoader;
import io.micronaut.context.env.PropertySourceLoader;
import io.micronaut.context.env.yaml.YamlPropertySourceLoader;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.imports.RemoteConfigImportMetadata;
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockingQueriesConfiguration;
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockedQueriesConsulClient;
import io.micronaut.discovery.config.ConfigDiscoveryConfiguration.Format;
import io.micronaut.jackson.core.env.JsonPropertySourceLoader;

/**
 * Create needed Consul {@link Watcher} based on configuration.
 *
 * @author LE GALL Benoît
 * @since 4.6.0
 */
@Factory
@Internal
final class WatchFactory {

    private static final String CONSUL_PATH_SEPARATOR = "/";

    private final Environment environment;
    private final BlockedQueriesConsulClient consulClient;
    private final BlockingQueriesConfiguration blockingQueriesConfiguration;
    private final PropertiesChangeHandler propertiesChangeHandler;
    private final WatchConfiguration watchConfiguration;

    WatchFactory(final Environment environment,
                 final BlockedQueriesConsulClient consulClient,
                 final BlockingQueriesConfiguration blockingQueriesConfiguration,
                 final PropertiesChangeHandler propertiesChangeHandler,
                 final WatchConfiguration watchConfiguration) {
        this.environment = environment;
        this.consulClient = consulClient;
        this.blockingQueriesConfiguration = blockingQueriesConfiguration;
        this.propertiesChangeHandler = propertiesChangeHandler;
        this.watchConfiguration = watchConfiguration;
    }

    @Singleton
    Watcher createWatcher(final ConsulConfiguration consulConfiguration) {
        final var kvPaths = computeKvPaths(consulConfiguration);
        final var importConfiguration = resolveWatchConfiguration();

        final var format = importConfiguration != null
            ? importConfiguration.getImportedFormat().map(Format::valueOf).orElse(consulConfiguration.getConfiguration().getFormat())
            : consulConfiguration.getConfiguration().getFormat();

        return switch (format) {
            case NATIVE -> watchNative(kvPaths);
            case JSON -> watchConfigurations(kvPaths, new JsonPropertySourceLoader());
            case YAML -> watchConfigurations(kvPaths, new YamlPropertySourceLoader());
            case PROPERTIES -> watchConfigurations(kvPaths, new PropertiesPropertySourceLoader());
            default ->
                throw new ConfigurationException("Unhandled configuration format: " + format);
        };
    }

    List<String> computeKvPaths(final ConsulConfiguration consulConfiguration) {
        final var importConfiguration = resolveWatchConfiguration();
        if (importConfiguration != null) {
            final var importedPaths = importConfiguration.getImportedPaths();
            if (importedPaths.isPresent()) {
                return importedPaths.get();
            }
        }
        final var applicationName = consulConfiguration.getServiceId().orElseThrow();
        final var configurationPath = getConfigurationPath(consulConfiguration);

        final var kvPaths = new ArrayList<String>();
        // Configuration shared by all applications
        final var commonConfigPath = configurationPath + DEFAULT_NAME;
        kvPaths.add(commonConfigPath);

        // Application-specific configuration
        final var applicationSpecificPath = configurationPath + applicationName;
        kvPaths.add(applicationSpecificPath);

        for (final var activeName : environment.getActiveNames()) {
            // Configuration shared by all applications by active environments
            kvPaths.add(toProfiledPath(commonConfigPath, activeName));
            // Application-specific configuration by active environments
            kvPaths.add(toProfiledPath(applicationSpecificPath, activeName));
        }

        return kvPaths;
    }

    private static String getConfigurationPath(final ConsulConfiguration consulConfiguration) {
        return consulConfiguration.getConfiguration().getPath()
            .map(path -> {
                if (!path.endsWith(CONSUL_PATH_SEPARATOR)) {
                    path += CONSUL_PATH_SEPARATOR;
                }

                return path;
            })
            .orElse(DEFAULT_PATH);
    }

    private static String toProfiledPath(final String resource, final String activeName) {
        return resource + "," + activeName;
    }

    private Watcher watchNative(final List<String> keyPaths) {
        return bindRefreshScope(new NativeWatcher(keyPaths, consulClient, blockingQueriesConfiguration, propertiesChangeHandler, watchConfiguration));
    }

    /**
     * The refreshes of imported configuration run within the lifecycle of the watcher, so none runs once it is stopped.
     */
    private Watcher bindRefreshScope(final AbstractWatcher<?> watcher) {
        propertiesChangeHandler.setRefreshScope(watcher::runWhileWatching);
        return watcher;
    }

    private Watcher watchConfigurations(final List<String> kvPaths,
                                        final PropertySourceLoader propertySourceLoader) {
        return bindRefreshScope(new ConfigurationsWatcher(kvPaths, consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceLoader, watchConfiguration));
    }

    private WatchConfiguration resolveWatchConfiguration() {
        final var configured = getProperty(WatchConfiguration.PREFIX, WatchConfiguration.class).orElse(null);
        if (configured != null && (configured.getImportedPaths().isPresent() || configured.getImportedFormat().isPresent())) {
            return configured;
        }
        return resolveImportedWatchConfiguration();
    }

    private WatchConfiguration resolveImportedWatchConfiguration() {
        if (!getProperty(RemoteConfigImportMetadata.CONSUL_WATCH_ENABLED, Boolean.class).orElse(false)) {
            return null;
        }
        final var watchPath = getProperty(RemoteConfigImportMetadata.CONSUL_WATCH_PATH, String.class).orElse(null);
        if (watchPath == null) {
            return null;
        }
        final var imported = new WatchConfiguration();
        imported.setImportedPaths(watchPath);
        getProperty(RemoteConfigImportMetadata.CONSUL_WATCH_FORMAT, String.class)
            .ifPresent(imported::setImportedFormat);
        return imported;
    }

    private <T> Optional<T> getProperty(String key, Class<T> propertyType) {
        return Optional.ofNullable(environment.getProperty(key, propertyType))
            .flatMap(property -> property);
    }

}
