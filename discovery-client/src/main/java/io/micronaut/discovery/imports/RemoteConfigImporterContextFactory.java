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
package io.micronaut.discovery.imports;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.ApplicationContextBuilder;
import io.micronaut.context.env.MapPropertySource;
import io.micronaut.context.env.PropertySource;
import io.micronaut.core.annotation.Internal;
import io.micronaut.discovery.config.ConfigurationClient;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Builds the importer-owned application context used to access existing distributed configuration clients.
 */
@Internal
public final class RemoteConfigImporterContextFactory {

    private static final Set<String> INCLUDED_PACKAGES = Set.of(
        "io.micronaut.context",
        "io.micronaut.core",
        "io.micronaut.discovery.consul",
        "io.micronaut.discovery.vault",
        "io.micronaut.discovery.spring",
        "io.micronaut.http",
        "io.micronaut.http.client",
        "io.micronaut.jackson",
        "io.micronaut.json",
        "io.micronaut.retry",
        "io.micronaut.runtime",
        "io.micronaut.scheduling",
        "io.micronaut.scheduling.executor"
    );

    // the imports, and the distributed configuration clients, are defined by the importer settings only
    private static final List<String> IMPORTER_SETTING_PREFIXES = List.of(
        "micronaut.config.import",
        "micronaut.config.client",
        "consul.",
        "vault.",
        "spring.cloud.config"
    );

    private static final String CONSUL_REGISTRATION_ENABLED = "consul.client.registration.enabled";
    private static final String CONSUL_DISCOVERY_ENABLED = "consul.client.discovery.enabled";
    private static final String CONSUL_CONFIG_ENABLED = "consul.client.config.enabled";
    private static final String CONSUL_HOST = "consul.client.host";
    private static final String CONSUL_PORT = "consul.client.port";
    private static final String SPRING_CLOUD_CONFIG_ENABLED = "spring.cloud.config.enabled";
    private static final String SPRING_CLOUD_CONFIG_URI = "spring.cloud.config.uri";
    private static final String VAULT_CONFIG_ENABLED = "vault.client.config.enabled";
    private static final String VAULT_CLIENT_URI = "vault.client.uri";
    private static final String IMPORTER_SOURCE_NAME = "remote-config-importer";
    private static final String APPLICATION_SOURCE_PREFIX = "remote-config-application-";

    public ApplicationContext build(Map<String, Object> providerProperties) {
        return build(providerProperties, List.of());
    }

    /**
     * Build the importer context with the configuration of the application that imports, so that the beans of the
     * application in the importer context, such as a custom token supplier, can be configured. The settings that
     * control the imports and the distributed configuration clients are not passed: the importer settings define them.
     *
     * @param providerProperties The importer settings
     * @param applicationSources The property sources of the application that imports
     * @return The started importer context
     */
    public ApplicationContext build(Map<String, Object> providerProperties, Collection<PropertySource> applicationSources) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(ConfigurationClient.ENABLED, false);
        properties.put(CONSUL_REGISTRATION_ENABLED, false);
        properties.put(CONSUL_DISCOVERY_ENABLED, false);
        properties.put(CONSUL_CONFIG_ENABLED, false);
        properties.put(SPRING_CLOUD_CONFIG_ENABLED, false);
        properties.put(VAULT_CONFIG_ENABLED, false);
        properties.putAll(providerProperties);

        if (properties.containsKey(CONSUL_HOST) || properties.containsKey(CONSUL_PORT)) {
            properties.put(CONSUL_CONFIG_ENABLED, true);
        }
        if (properties.containsKey(VAULT_CLIENT_URI)) {
            properties.put(VAULT_CONFIG_ENABLED, true);
        }
        if (properties.containsKey(SPRING_CLOUD_CONFIG_URI)) {
            properties.put(SPRING_CLOUD_CONFIG_ENABLED, true);
        }

        ApplicationContextBuilder builder = ApplicationContext.builder()
            .beanConfigurationsPredicate(beanConfiguration -> INCLUDED_PACKAGES.stream().anyMatch(beanConfiguration.getPackage().getName()::startsWith))
            .eventsEnabled(false)
            .eagerBeansEnabled(false)
            .deducePackage(false)
            .bootstrapEnvironment(false)
            .deduceCloudEnvironment(false)
            .enableDefaultPropertySources(false)
            .propertySources(importerSource(properties));
        int index = 0;
        for (PropertySource source : applicationSources) {
            builder.propertySources(withoutImporterSettings(source, index++));
        }

        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        if (contextClassLoader != null) {
            builder.classLoader(contextClassLoader);
        }
        return builder.start();
    }

    private static PropertySource importerSource(Map<String, Object> properties) {
        return new MapPropertySource(IMPORTER_SOURCE_NAME, properties) {
            @Override
            public int getOrder() {
                // the importer settings take precedence over the configuration of the application
                return Integer.MAX_VALUE;
            }

            @Override
            public Origin getOrigin() {
                return Origin.of("config");
            }
        };
    }

    /**
     * The environment registers its property sources by name, so each source of the application is given a name of
     * its own: it must not replace the importer settings, nor another source of the application of the same name.
     */
    private static PropertySource withoutImporterSettings(PropertySource source, int index) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (String key : source) {
            if (!isImporterSetting(key, source.getConvention())) {
                values.put(key, source.get(key));
            }
        }
        return new MapPropertySource(APPLICATION_SOURCE_PREFIX + index + ':' + source.getName(), values) {
            @Override
            public int getOrder() {
                return source.getOrder();
            }

            @Override
            public PropertyConvention getConvention() {
                return source.getConvention();
            }

            @Override
            public Origin getOrigin() {
                return source.getOrigin();
            }
        };
    }

    private static boolean isImporterSetting(String key, PropertySource.PropertyConvention convention) {
        String name = convention == PropertySource.PropertyConvention.ENVIRONMENT_VARIABLE
            ? key.toLowerCase(Locale.ENGLISH).replace('_', '.')
            : key.toLowerCase(Locale.ENGLISH).replace("config-client", "config.client");
        return IMPORTER_SETTING_PREFIXES.stream().anyMatch(name::startsWith);
    }
}
