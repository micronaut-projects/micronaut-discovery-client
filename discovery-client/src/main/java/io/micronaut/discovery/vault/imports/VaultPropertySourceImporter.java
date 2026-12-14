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
package io.micronaut.discovery.vault.imports;

import io.micronaut.context.env.PropertySource;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.util.ConnectionString;
import io.micronaut.discovery.config.RetryablePropertySourceImporter;
import io.micronaut.discovery.imports.RemoteConfigImporterContextFactory;
import io.micronaut.discovery.imports.RemoteConfigImportOptionBinder;
import io.micronaut.discovery.imports.RemoteConfigImportSources;
import io.micronaut.discovery.vault.config.VaultClientConfiguration;
import io.micronaut.retry.RetryPolicy;

import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.Environment;
import io.micronaut.context.env.EnvironmentPropertySource;
import io.micronaut.context.env.PropertySourcePropertyResolver;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Property source importer for explicit Vault secret paths.
 */
@Internal
public final class VaultPropertySourceImporter extends RetryablePropertySourceImporter<VaultPropertySourceImporter.VaultImport> {

    private static final int DEFAULT_PORT = 8200;
    private static final Logger LOG = LoggerFactory.getLogger(VaultPropertySourceImporter.class);
    private static final String VAULT_URI = VaultClientConfiguration.PREFIX + ".uri";
    private static final String TOKEN = "token";
    private static final String APPROLE = "approle";
    private static final String HTTP = "http://";
    private static final Set<String> SENSITIVE_OPTIONS = Set.of(TOKEN);
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final Map<String, String> CLIENT_OPTIONS = Map.of(
        "authentication", VaultClientConfiguration.PREFIX + ".authentication",
        "app-role-path", VaultClientConfiguration.VaultClientAppRoleConfiguration.PREFIX + ".path",
        "kubernetes-role", VaultClientConfiguration.VaultClientKubernetesConfiguration.PREFIX + ".role",
        "kubernetes-path", VaultClientConfiguration.VaultClientKubernetesConfiguration.PREFIX + ".path",
        "service-account-token-file", VaultClientConfiguration.VaultClientKubernetesConfiguration.PREFIX + ".service-account-token-file",
        "namespace", VaultClientConfiguration.PREFIX + ".namespace"
    );

    private final RemoteConfigImportOptionBinder optionBinder = new RemoteConfigImportOptionBinder();
    private final RemoteConfigImporterContextFactory contextFactory = new RemoteConfigImporterContextFactory();
    private final VaultImportSupport importSupport = new VaultImportSupport();
    // the importers belong to one load of the imports
    private final RemoteConfigImportSources.Occurrences occurrences = new RemoteConfigImportSources.Occurrences();
    private @Nullable ApplicationContext applicationContext;
    private @Nullable Map<String, Object> cachedContextProperties;
    // the configuration of the application the importer context was built with
    private @Nullable List<PropertySource.Origin> cachedApplicationOrigins;

    @Override
    public String getProvider() {
        return "vault";
    }

    @Override
    protected VaultImport newImportDeclaration(ConnectionString connectionString, RetryPolicy retryPolicy) {
        return new VaultImport(
            connectionString,
            buildContextProperties(connectionString),
            connectionString.getPath(),
            connectionString.isOptional(),
            retryPolicy
        );
    }

    @Override
    protected VaultImport newImportDeclaration(ConvertibleValues<Object> values, RetryPolicy retryPolicy) {
        for (String option : values.names()) {
            RemoteConfigImportOptionBinder.rejectPropertyOnlyOption(getProvider(), option);
        }
        String uri = values.get("uri", String.class)
            .or(() -> values.get("url", String.class))
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [vault] requires non-blank ['uri']"));
        String secretPath = values.get("path", String.class)
            .filter(v -> !v.isBlank())
            .orElseThrow(() -> new ConfigurationException("Config import provider [vault] requires non-blank ['path']"));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(VAULT_URI, uri);
        values.get(TOKEN, String.class).ifPresent(v -> properties.put("vault.client.token", v));
        values.get("kv-version", String.class).ifPresent(v -> properties.put("vault.client.kv-version", v));
        values.get("secret-engine-name", String.class).ifPresent(v -> properties.put("vault.client.secret-engine-name", v));
        values.get("path-prefix", String.class).ifPresent(v -> properties.put("vault.client.path-prefix", v));
        values.get("fail-fast", Boolean.class).ifPresent(v -> properties.put("vault.client.fail-fast", v));
        values.get("read-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.vault.read-timeout", v));
        values.get("connect-timeout", String.class).ifPresent(v -> properties.put("micronaut.http.services.vault.connect-timeout", v));
        CLIENT_OPTIONS.forEach((option, property) ->
            values.get(option, String.class).ifPresent(v -> properties.put(property, v)));

        return new VaultImport(null, properties, secretPath, values.get("optional", Boolean.class).orElse(false), retryPolicy);
    }

    @Override
    protected Optional<PropertySource> importRetryablePropertySource(ImportContext<VaultImport> context) {
        Optional<PropertySource> imported = importVault(context);
        // as Core does, a later occurrence of the declaration is traced knowing whether this one imported a source
        occurrences.imported(context, imported.isPresent());
        return imported;
    }

    private Optional<PropertySource> importVault(ImportContext<VaultImport> context) {
        VaultImport declaration = context.importDeclaration();
        List<PropertySource> applicationSources = RemoteConfigImportSources.of(context);
        Map<String, Object> properties = withApplicationCredentials(declaration.properties(), context);

        warnIfCredentialsSentInClear(properties);
        // the configuration of the application includes the file that declares the import when it is itself imported
        ApplicationContext importerContext = getOrCreateContext(properties, applicationSources);
        Map<String, Object> imported = importSupport.load(importerContext, declaration.secretPath(), declaration.optional());
        if (imported.isEmpty()) {
            return Optional.empty();
        }
        // the canonical location contains the credentials given in the import URI
        ConnectionString connectionString = declaration.connectionString();
        String name = connectionString != null
            ? RemoteConfigImportOptionBinder.redactedLocation(connectionString, SENSITIVE_OPTIONS)
            : getProvider() + ":" + declaration.secretPath();
        return Optional.of(PropertySource.of(name, imported, EnvironmentPropertySource.POSITION + 100));
    }

    @Override
    protected void closeRetryableImporter() {
        if (applicationContext != null) {
            applicationContext.close();
            applicationContext = null;
            cachedContextProperties = null;
        }
    }

    /**
     * The AppRole credentials of an import are read from the properties of the application, not from its declaration.
     */
    /**
     * @return The values that identify a declaration, as Core identifies it, its retry options included
     */
    private static List<Object> keyOf(VaultImport declaration) {
        return Arrays.asList(declaration.connectionString(), declaration.properties(), declaration.secretPath(), declaration.optional(),
            RemoteConfigImportSources.retryKey(declaration.retryPolicy()));
    }

    /**
     * @return Whether the fields of a structured declaration declare the import
     */
    private boolean declares(Map<String, Object> fields, ImportContext<VaultImport> context) {
        try {
            return keyOf(newImportDeclaration(ConvertibleValues.of(fields)).declaration()).equals(keyOf(context.importDeclaration()));
        } catch (RuntimeException e) {
            // Core rejects the declaration
            return false;
        }
    }

    private Map<String, Object> withApplicationCredentials(Map<String, Object> properties, ImportContext<VaultImport> context) {
        Object authentication = properties.get(VaultClientConfiguration.PREFIX + ".authentication");
        if (authentication == null || !APPROLE.equalsIgnoreCase(authentication.toString())) {
            // the AppRole credentials, which may be placeholders of unset variables, are only resolved for an AppRole login
            return properties;
        }
        Map<String, Object> withCredentials = new LinkedHashMap<>(properties);
        Environment environment = context.environment();
        try (PropertySourcePropertyResolver application = new PropertySourcePropertyResolver(environment.getConversionService(), false, environment.getClassLoader())) {
            // the configuration of the application, with the files it imports before this import is resolved
            RemoteConfigImportSources.withImportedFiles(context, getProvider(),
                fields -> declares(fields, context), occurrences.of(context, keyOf(context.importDeclaration()))).forEach(application::addPropertySource);
            for (String property : RemoteConfigImportOptionBinder.propertyOnlyProperties(getProvider())) {
                application.getProperty(property, String.class).ifPresent(value -> withCredentials.putIfAbsent(property, value));
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ConfigurationException("Failed to close the resolver of the Vault AppRole credentials: " + e.getMessage(), e);
        }
        return withCredentials;
    }

    private Map<String, Object> buildContextProperties(ConnectionString connectionString) {
        Map<String, Object> bound = optionBinder.bind(connectionString);
        boolean secure = parseSecure(bound.remove(RemoteConfigImportOptionBinder.VAULT_IMPORT_SECURE));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put(VAULT_URI, buildUri(connectionString, secure));
        properties.putAll(bound);
        return properties;
    }

    private String buildUri(ConnectionString connectionString, boolean secure) {
        ConnectionString.HostPort hostPort = connectionString.getHosts().getFirst();
        Integer port = hostPort.port();
        return (secure ? "https://" : HTTP) + hostPort.host() + ':' + (port == null ? DEFAULT_PORT : port);
    }

    /**
     * A typo must not silently select HTTP, as the boolean conversion maps any unrecognized value to {@code false}.
     */
    private static boolean parseSecure(@Nullable Object value) {
        if (value == null) {
            return false;
        }
        String text = value.toString().trim();
        if ("true".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text)) {
            return false;
        }
        throw new ConfigurationException("Config import provider [vault] option ['secure'] must be true or false, but was: " + text);
    }

    /**
     * A token, or the credentials of a login, sent over plain HTTP can be read on the network.
     */
    private static void warnIfCredentialsSentInClear(Map<String, Object> properties) {
        Object uri = properties.get(VAULT_URI);
        if (uri == null || !uri.toString().regionMatches(true, 0, HTTP, 0, HTTP.length())) {
            return;
        }
        Object authentication = properties.get(VaultClientConfiguration.PREFIX + ".authentication");
        boolean credentials = properties.containsKey(VaultClientConfiguration.PREFIX + ".token")
            || authentication != null && !TOKEN.equalsIgnoreCase(authentication.toString());
        if (!credentials) {
            return;
        }
        String host = URI.create(uri.toString()).getHost();
        if (host != null && !LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ENGLISH)) && LOG.isWarnEnabled()) {
            LOG.warn("The Vault config import sends credentials to [{}] over plain HTTP. Use secure=true or an https:// uri.", host);
        }
    }

    private ApplicationContext getOrCreateContext(Map<String, Object> properties, Collection<PropertySource> applicationSources) {
        List<PropertySource.Origin> applicationOrigins = applicationSources.stream().map(PropertySource::getOrigin).toList();
        if (applicationContext == null || !properties.equals(cachedContextProperties)
            || !applicationOrigins.equals(cachedApplicationOrigins)) {
            close();
            cachedContextProperties = new LinkedHashMap<>(properties);
            cachedApplicationOrigins = applicationOrigins;
            // the beans of the application, such as a custom token supplier, are configured by the application
            applicationContext = contextFactory.build(properties, applicationSources);
        }
        return applicationContext;
    }

    /**
     * Typed Vault import declaration.
     *
     * @param connectionString The parsed import connection string, if available
     * @param properties The importer child-context properties
     * @param secretPath The explicit Vault secret path
     * @param optional Whether the import is optional
     * @param retryPolicy The resolved import retry policy
     */
    public record VaultImport(@Nullable ConnectionString connectionString,
                              Map<String, Object> properties,
                              String secretPath,
                              boolean optional,
                              RetryPolicy retryPolicy) {
    }
}
