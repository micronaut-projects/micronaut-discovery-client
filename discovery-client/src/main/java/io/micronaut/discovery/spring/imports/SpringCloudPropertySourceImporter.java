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
package io.micronaut.discovery.spring.imports;

import io.micronaut.context.env.PropertySource;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.util.ConnectionString;
import io.micronaut.discovery.config.RetryablePropertySourceImporter;
import io.micronaut.discovery.imports.RemoteConfigImporterContextFactory;
import io.micronaut.discovery.imports.RemoteConfigImportOptionBinder;
import io.micronaut.discovery.spring.config.SpringCloudClientConfiguration;
import io.micronaut.retry.RetryPolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.EnvironmentPropertySource;
import io.micronaut.context.env.PropertySourcePropertyResolver;
import io.micronaut.core.naming.conventions.StringConvention;
import io.micronaut.discovery.imports.RemoteConfigImportSources;
import io.micronaut.core.util.StringUtils;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Property source importer for explicit Spring Cloud Config Server paths.
 */
@Internal
public final class SpringCloudPropertySourceImporter extends RetryablePropertySourceImporter<SpringCloudPropertySourceImporter.SpringCloudImport> {

    private static final String PROVIDER = "springcloud";
    private static final String LABEL = "spring.cloud.config.label";
    private static final String HEADERS = SpringCloudClientConfiguration.PREFIX + ".headers";
    private static final String HEADERS_PREFIX = HEADERS + ".";
    private static final Set<String> SENSITIVE_OPTIONS = Set.of("password");
    // read from the configuration of the application, unless the import declares the Basic credentials
    private static final List<String> APPLICATION_CREDENTIALS = Stream.concat(
        RemoteConfigImportOptionBinder.propertyOnlyProperties(PROVIDER).stream(),
        Stream.of(SpringCloudClientConfiguration.PREFIX + ".username", SpringCloudClientConfiguration.PREFIX + ".password")
    ).toList();
    private static final int DEFAULT_PORT = 8888;

    private final RemoteConfigImportOptionBinder optionBinder = new RemoteConfigImportOptionBinder();
    private final RemoteConfigImporterContextFactory contextFactory = new RemoteConfigImporterContextFactory();
    private final SpringCloudImportSupport importSupport = new SpringCloudImportSupport();
    // the importers belong to one load of the imports
    private final RemoteConfigImportSources.Occurrences occurrences = new RemoteConfigImportSources.Occurrences();
    private @Nullable ApplicationContext applicationContext;
    private @Nullable Map<String, Object> cachedContextProperties;

    @Override
    public String getProvider() {
        return PROVIDER;
    }

    @Override
    protected SpringCloudImport newImportDeclaration(ConnectionString connectionString, RetryPolicy retryPolicy) {
        Map<String, Object> properties = buildContextProperties(connectionString);
        String[] segments = parseImportPath(connectionString);
        String applicationName = segments[0];
        String profiles = segments[1];
        String label = (String) properties.get(LABEL);
        return new SpringCloudImport(connectionString, properties, applicationName, profiles, label, connectionString.isOptional(), retryPolicy);
    }

    @Override
    protected SpringCloudImport newImportDeclaration(ConvertibleValues<Object> values, RetryPolicy retryPolicy) {
        for (String option : values.names()) {
            RemoteConfigImportOptionBinder.rejectPropertyOnlyOption(PROVIDER, option);
        }
        String uri = values.get("uri", String.class)
            .or(() -> values.get("url", String.class))
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [springcloud] requires non-blank ['uri']"));
        String applicationName = values.get("application", String.class)
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [springcloud] requires non-blank ['application']"));
        String profiles = values.get("profiles", String.class)
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [springcloud] requires non-blank ['profiles']"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(SpringCloudClientConfiguration.PREFIX + ".uri", uri);
        values.get("label", String.class).ifPresent(v -> properties.put(LABEL, v));
        values.get("username", String.class).ifPresent(v -> properties.put("spring.cloud.config.username", v));
        values.get("password", String.class).ifPresent(v -> properties.put("spring.cloud.config.password", v));
        values.get("fail-fast", Boolean.class).ifPresent(v -> properties.put("spring.cloud.config.fail-fast", v));
        values.get("read-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.springcloudconfig.read-timeout", v));
        values.get("connect-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.springcloudconfig.connect-timeout", v));

        return new SpringCloudImport(null, properties, applicationName, profiles, label(properties), values.get("optional", Boolean.class).orElse(false), retryPolicy);
    }

    @Override
    protected Optional<PropertySource> importRetryablePropertySource(ImportContext<SpringCloudImport> context) {
        Optional<PropertySource> imported = importSpringCloud(context);
        // as Core does, a later occurrence of the declaration is traced knowing whether this one imported a source
        occurrences.imported(context, imported.isPresent());
        return imported;
    }

    private Optional<PropertySource> importSpringCloud(ImportContext<SpringCloudImport> context) {
        SpringCloudImport declaration = context.importDeclaration();
        String applicationName = declaration.applicationName();
        String profiles = declaration.profiles();
        Map<String, Object> properties = withApplicationCredentials(declaration.properties(), context);

        ApplicationContext importerContext = getOrCreateContext(properties);
        Map<String, Object> imported = importSupport.load(importerContext, applicationName, profiles, declaration.label(), declaration.optional());
        if (imported.isEmpty()) {
            return Optional.empty();
        }
        // the canonical location contains the credentials given in the import URI
        ConnectionString connectionString = declaration.connectionString();
        String propertySourceName = connectionString != null
            ? RemoteConfigImportOptionBinder.redactedLocation(connectionString, SENSITIVE_OPTIONS)
            : PROVIDER + "://" + applicationName + '/' + profiles;
        return Optional.of(PropertySource.of(propertySourceName, imported, EnvironmentPropertySource.POSITION + 100));
    }

    @Override
    protected void closeRetryableImporter() {
        if (applicationContext != null) {
            applicationContext.close();
            applicationContext = null;
            cachedContextProperties = null;
        }
    }

    private Map<String, Object> buildContextProperties(ConnectionString connectionString) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(SpringCloudClientConfiguration.PREFIX + ".uri", buildUri(connectionString));
        properties.putAll(optionBinder.bind(connectionString));
        return properties;
    }

    /**
     * @return The values that identify a declaration, as Core identifies it, its retry options included
     */
    private static List<Object> keyOf(SpringCloudImport declaration) {
        return Arrays.asList(declaration.connectionString(), declaration.properties(), declaration.applicationName(),
            declaration.profiles(), declaration.label(), declaration.optional(), RemoteConfigImportSources.retryKey(declaration.retryPolicy()));
    }

    /**
     * @return Whether the fields of a structured declaration declare the import
     */
    private boolean declares(Map<String, Object> fields, ImportContext<SpringCloudImport> context) {
        try {
            return keyOf(newImportDeclaration(ConvertibleValues.of(fields)).declaration()).equals(keyOf(context.importDeclaration()));
        } catch (RuntimeException e) {
            // Core rejects the declaration
            return false;
        }
    }

    /**
     * The tokens and the request headers of an import are read from the properties of the application, not from its
     * declaration, and so are the Basic credentials when the import does not declare them.
     */
    private Map<String, Object> withApplicationCredentials(Map<String, Object> properties, ImportContext<SpringCloudImport> context) {
        Environment environment = context.environment();
        Map<String, Object> withCredentials = new LinkedHashMap<>(properties);
        try (PropertySourcePropertyResolver application = new PropertySourcePropertyResolver(environment.getConversionService(), false, environment.getClassLoader())) {
            // the configuration of the application, with the files it imports before this import is resolved
            RemoteConfigImportSources.withImportedFiles(context, PROVIDER,
                fields -> declares(fields, context), occurrences.of(context, keyOf(context.importDeclaration()))).forEach(application::addPropertySource);
            for (String property : APPLICATION_CREDENTIALS) {
                application.getProperty(property, String.class).ifPresent(value -> withCredentials.putIfAbsent(property, value));
            }
            application.getProperties(HEADERS, StringConvention.RAW).forEach((name, value) -> {
                if (value != null) {
                    withCredentials.putIfAbsent(HEADERS_PREFIX + name, value.toString());
                }
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigurationException("Failed to close the resolver of the Spring Cloud Config credentials: " + e.getMessage(), e);
        }
        return withCredentials;
    }

    private @Nullable String label(Map<String, Object> properties) {
        return (String) properties.get(LABEL);
    }

    private String buildUri(ConnectionString connectionString) {
        ConnectionString.HostPort hostPort = connectionString.getHosts().getFirst();
        Integer port = hostPort.port();
        return "http://" + hostPort.host() + ':' + (port == null ? DEFAULT_PORT : port);
    }

    private String[] parseImportPath(ConnectionString connectionString) {
        String path = connectionString.getPath();
        String[] segments = path.split("/", -1);
        if (segments.length < 2 || StringUtils.isEmpty(segments[0]) || StringUtils.isEmpty(segments[1])) {
            throw new ConfigurationException("Config import provider [springcloud] requires path '<application>/<profiles>': " + connectionString);
        }
        return segments;
    }

    private ApplicationContext getOrCreateContext(Map<String, Object> properties) {
        if (applicationContext == null || !properties.equals(cachedContextProperties)) {
            close();
            cachedContextProperties = new LinkedHashMap<>(properties);
            applicationContext = contextFactory.build(properties);
        }
        return applicationContext;
    }

    /**
     * Typed Spring Cloud Config import declaration.
     *
     * @param connectionString The parsed import connection string, if available
     * @param properties The importer child-context properties
     * @param applicationName The target application name
     * @param profiles The target profile list
     * @param label The optional Config Server label
     * @param optional Whether the import is optional
     * @param retryPolicy The resolved import retry policy
     */
    public record SpringCloudImport(@Nullable ConnectionString connectionString,
                                    Map<String, Object> properties,
                                    String applicationName,
                                    String profiles,
                                    @Nullable String label,
                                    boolean optional,
                                    RetryPolicy retryPolicy) {
    }
}
