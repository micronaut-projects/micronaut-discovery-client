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

import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.util.ConnectionString;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Binds shared and provider-specific query parameters from distributed config import URIs.
 */
@Internal
public final class RemoteConfigImportOptionBinder {

    public static final String FORMAT_NATIVE = "native";
    public static final String FORMAT_JSON = "json";
    public static final String FORMAT_YAML = "yaml";
    public static final String FORMAT_YML = "yml";
    public static final String FORMAT_PROPERTIES = "properties";
    public static final String FORMAT_FILE = "file";

    /**
     * The option of a {@code vault://} import that selects HTTPS, bound to this key and removed by the importer.
     */
    public static final String VAULT_IMPORT_SECURE = "vault.client.import.secure";

    private static final String REDACTED = "******";
    private static final String RETRY_ATTEMPTS = "retry-attempts";
    private static final String FAIL_FAST = "fail-fast";
    private static final String PROVIDER_CONSUL = "consul";
    private static final String PROVIDER_VAULT = "vault";
    private static final String PROVIDER_SPRING_CLOUD = "springcloud";
    private static final String CONSUL_ACL_TOKEN = "consul.client.acl-token";
    private static final String VAULT_TOKEN = "vault.client.token";
    private static final String SPRING_CLOUD_CONFIG_USERNAME = "spring.cloud.config.username";
    private static final String SPRING_CLOUD_CONFIG_PASSWORD = "spring.cloud.config.password";
    private static final List<String> SPRING_CLOUD_HEADER_OPTION_PREFIXES = List.of("header.", "headers.");
    private static final String SPRING_CLOUD_CONFIG_HEADERS_PREFIX = "spring.cloud.config.headers.";

    private static final Map<String, String> COMMON_OPTIONS = Map.of(
        RETRY_ATTEMPTS, RETRY_ATTEMPTS,
        "retry-count", RETRY_ATTEMPTS,
        "retry-delay", "retry-delay",
        "retry-max-delay", "retry-max-delay",
        "retry-multiplier", "retry-multiplier",
        "retry-jitter", "retry-jitter",
        "read-timeout", "read-timeout",
        "connect-timeout", "connect-timeout"
    );

    /**
     * Credentials that an import does not take, as its declaration names the property source it imports: they are
     * read from these properties of the application.
     */
    private static final Map<String, Map<String, String>> PROPERTY_ONLY_OPTIONS = Map.of(
        PROVIDER_VAULT, Map.of(
            "role-id", "vault.client.app-role.role-id",
            "secret-id", "vault.client.app-role.secret-id"
        ),
        PROVIDER_SPRING_CLOUD, Map.of(
            "token", "spring.cloud.config.token",
            "bearer-token", "spring.cloud.config.bearer-token"
        )
    );

    private static final Map<String, Map<String, String>> PROVIDER_OPTIONS = Map.of(
        PROVIDER_CONSUL, Map.of(
            "format", "consul.client.config.format",
            "dc", "consul.client.config.datacenter",
            "acl-token", CONSUL_ACL_TOKEN,
            "secure", "consul.client.secure",
            FAIL_FAST, "consul.client.config.fail-fast",
            "watch", "micronaut.discovery.consul.import.watch"
        ),
        PROVIDER_VAULT, Map.ofEntries(
            Map.entry("token", VAULT_TOKEN),
            Map.entry("kv-version", "vault.client.kv-version"),
            Map.entry("secret-engine-name", "vault.client.secret-engine-name"),
            Map.entry("path-prefix", "vault.client.path-prefix"),
            Map.entry(FAIL_FAST, "vault.client.fail-fast"),
            Map.entry("secure", VAULT_IMPORT_SECURE),
            Map.entry("authentication", "vault.client.authentication"),
            Map.entry("app-role-path", "vault.client.app-role.path"),
            Map.entry("kubernetes-role", "vault.client.kubernetes.role"),
            Map.entry("kubernetes-path", "vault.client.kubernetes.path"),
            Map.entry("service-account-token-file", "vault.client.kubernetes.service-account-token-file"),
            Map.entry("namespace", "vault.client.namespace")
        ),
        PROVIDER_SPRING_CLOUD, Map.of(
            "label", "spring.cloud.config.label",
            "username", SPRING_CLOUD_CONFIG_USERNAME,
            "password", SPRING_CLOUD_CONFIG_PASSWORD,
            FAIL_FAST, "spring.cloud.config.fail-fast"
        )
    );

    public Map<String, Object> bind(ConnectionString connectionString) {
        String protocol = connectionString.protocol();
        Map<String, String> providerOptions = PROVIDER_OPTIONS.get(protocol);
        if (providerOptions == null) {
            throw new ConfigurationException("Unsupported import protocol: " + protocol);
        }

        Map<String, Object> bound = new LinkedHashMap<>();
        bindUserInfo(connectionString, protocol, bound);
        for (Map.Entry<String, String> option : connectionString.options().entrySet()) {
            rejectPropertyOnlyOption(protocol, option.getKey());
            bindOption(connectionString, protocol, providerOptions, option.getKey(), option.getValue(), bound);
        }

        return bound;
    }

    private void bindOption(ConnectionString connectionString,
                            String protocol,
                            Map<String, String> providerOptions,
                            String key,
                            String value,
                            Map<String, Object> bound) {
        String normalizedCommon = COMMON_OPTIONS.get(key);
        if (normalizedCommon != null) {
            if (RETRY_ATTEMPTS.equals(key)) {
                bound.put(normalizedCommon, value);
            } else {
                bound.computeIfAbsent(normalizedCommon, ignored -> value);
            }
        } else {
            String propertyName = providerOptions.get(key);
            if (propertyName == null) {
                throw unsupportedOption(connectionString, key, providerOptions.keySet());
            }
            bound.put(propertyName, value);
        }
    }

    private void bindUserInfo(ConnectionString connectionString, String protocol, Map<String, Object> bound) {
        String username = connectionString.getUsername().orElse(null);
        String password = connectionString.getPassword().orElse(null);
        switch (protocol) {
            case PROVIDER_CONSUL -> {
                if (username instanceof String value && !value.isEmpty()) {
                    bound.put(CONSUL_ACL_TOKEN, value);
                }
            }
            case PROVIDER_VAULT -> {
                if (username instanceof String value && !value.isEmpty()) {
                    bound.put(VAULT_TOKEN, value);
                }
            }
            case PROVIDER_SPRING_CLOUD -> {
                if (username instanceof String value && !value.isEmpty()) {
                    bound.put(SPRING_CLOUD_CONFIG_USERNAME, value);
                }
                if (password instanceof String value && !value.isEmpty()) {
                    bound.put(SPRING_CLOUD_CONFIG_PASSWORD, value);
                }
            }
            default -> {
                // No user-info binding for other protocols.
            }
        }
    }

    /**
     * The location of an import without its credentials, to name its property source and in messages: the user
     * information is removed and the values of the given options are masked.
     *
     * @param connectionString The import connection string
     * @param sensitiveOptions The options whose values are credentials
     * @return The location of the import without its credentials
     */
    public static String redactedLocation(ConnectionString connectionString, Set<String> sensitiveOptions) {
        StringBuilder out = new StringBuilder(connectionString.protocol()).append("://");
        List<ConnectionString.HostPort> hosts = connectionString.hosts();
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            ConnectionString.HostPort hostPort = hosts.get(i);
            out.append(hostPort.host());
            if (hostPort.port() != null) {
                out.append(':').append(hostPort.port());
            }
        }
        String path = connectionString.path();
        if (!hosts.isEmpty() && !path.isEmpty()) {
            out.append('/');
        }
        out.append(path);
        String options = new TreeMap<>(connectionString.options()).entrySet().stream()
            .map(option -> option.getKey() + '=' + (sensitiveOptions.contains(option.getKey()) ? REDACTED : option.getValue()))
            .collect(Collectors.joining("&"));
        if (!options.isEmpty()) {
            out.append('?').append(options);
        }
        return out.toString();
    }

    /**
     * @param provider The provider of an import
     * @return The properties of the application that the credentials of its imports are read from
     */
    public static Collection<String> propertyOnlyProperties(String provider) {
        return PROPERTY_ONLY_OPTIONS.getOrDefault(provider, Map.of()).values();
    }

    /**
     * Rejects an option of an import whose value is a credential that is read from a property only.
     *
     * @param provider The provider of the import
     * @param option The option of the import
     * @throws ConfigurationException if the option is a credential read from a property only
     */
    public static void rejectPropertyOnlyOption(String provider, String option) {
        String property = PROPERTY_ONLY_OPTIONS.getOrDefault(provider, Map.of()).get(option);
        if (property == null && PROVIDER_SPRING_CLOUD.equals(provider)) {
            // the request headers: header.<name> of a URI, headers or headers.<name> of a structured declaration
            for (String prefix : SPRING_CLOUD_HEADER_OPTION_PREFIXES) {
                if (option.startsWith(prefix) && option.length() > prefix.length()) {
                    property = SPRING_CLOUD_CONFIG_HEADERS_PREFIX + option.substring(prefix.length());
                }
            }
            if ("headers".equals(option)) {
                property = SPRING_CLOUD_CONFIG_HEADERS_PREFIX + "<name>";
            }
        }
        if (property != null) {
            throw new ConfigurationException("The option '" + option + "' of a " + provider
                + " config import is not supported: set the " + property + " property instead, for example from an environment variable");
        }
    }

    private static ConfigurationException unsupportedOption(ConnectionString connectionString, String option, Set<String> supportedOptions) {
        return new ConfigurationException(
            "Unsupported query parameter '" + option + "' for import protocol '" + connectionString.protocol() + "'. Supported provider options: " + supportedOptions
        );
    }
}
