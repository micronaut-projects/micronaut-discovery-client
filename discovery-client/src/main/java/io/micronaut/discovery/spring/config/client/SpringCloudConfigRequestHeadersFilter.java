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
package io.micronaut.discovery.spring.config.client;

import io.micronaut.context.annotation.BootstrapContextCompatible;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.exceptions.ConfigurationException;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.discovery.spring.config.SpringCloudClientConfiguration;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.filter.ClientFilterChain;
import io.micronaut.http.filter.HttpClientFilter;
import jakarta.inject.Singleton;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Adds the configured custom headers, the {@value #CONFIG_TOKEN_HEADER} header and bearer authorization
 * to every request sent to the Spring Cloud Config Server.
 *
 * <p>The credentials are only sent to the origin of the configured server: when the server redirects to another
 * origin, the filter, which runs again for the redirect, removes them from the request instead. Clients that follow
 * redirects without running the filters again, such as the JDK HTTP client, leave them out through
 * {@link SpringCloudClientConfiguration#getRedirectCrossOriginFilteredHeaders()}.</p>
 *
 * @since 5.3.0
 */
@Internal
@Singleton
@SpringCloudConfigFilterMatcher
@BootstrapContextCompatible
@Requires(beans = SpringCloudClientConfiguration.class)
public final class SpringCloudConfigRequestHeadersFilter implements HttpClientFilter {

    /**
     * The header used by Spring Cloud Config Server to pass a token to backends such as Vault.
     */
    public static final String CONFIG_TOKEN_HEADER = "X-Config-Token";

    private final SpringCloudClientConfiguration configuration;

    /**
     * @param configuration The Spring Cloud Config client configuration
     */
    SpringCloudConfigRequestHeadersFilter(SpringCloudClientConfiguration configuration) {
        this.configuration = configuration;
    }

    @Override
    public Publisher<? extends HttpResponse<?>> doFilter(MutableHttpRequest<?> request, ClientFilterChain chain) {
        try {
            // also enforced here for callers of SpringCloudConfigClient that bypass the configuration client
            validateAuthorization(configuration);
        } catch (ConfigurationException e) {
            return Publishers.just(e);
        }
        if (isConfiguredServer(request.getUri())) {
            for (Map.Entry<String, String> header : configuration.getHeaders().entrySet()) {
                request.getHeaders().set(header.getKey(), header.getValue());
            }
            configuration.getToken().ifPresent(token -> request.getHeaders().set(CONFIG_TOKEN_HEADER, token));
            // set rather than added: a redirect to the same origin already carries the header of the redirected request
            configuration.getBearerToken().ifPresent(token -> request.getHeaders().set(HttpHeaders.AUTHORIZATION, "Bearer " + token));
        } else {
            // a redirect to another origin: the credentials copied from the redirected request are not sent there
            for (String name : configuration.getHeaders().keySet()) {
                request.getHeaders().remove(name);
            }
            if (configuration.getToken().isPresent()) {
                request.getHeaders().remove(CONFIG_TOKEN_HEADER);
            }
            request.getHeaders().remove(HttpHeaders.AUTHORIZATION);
        }
        return chain.proceed(request);
    }

    /**
     * @param requestUri The URI of the request
     * @return Whether the request is sent to the origin of one of the configured servers
     */
    private boolean isConfiguredServer(URI requestUri) {
        if (requestUri.getHost() == null) {
            // a relative URI is resolved against the configured server
            return true;
        }
        String configured = configuration.getUri().orElse(null);
        if (configured == null) {
            return false;
        }
        for (String server : configured.split(",")) {
            URI serverUri;
            try {
                serverUri = URI.create(server.trim());
            } catch (IllegalArgumentException _) {
                // a malformed configured URI matches no request
                continue;
            }
            if (sameOrigin(serverUri, requestUri)) {
                return true;
            }
        }
        return false;
    }

    private static boolean sameOrigin(URI first, URI second) {
        String firstScheme = lowerCase(first.getScheme());
        return firstScheme != null
            && firstScheme.equals(lowerCase(second.getScheme()))
            && first.getHost() != null
            && first.getHost().equalsIgnoreCase(second.getHost())
            && port(first) == port(second);
    }

    private static @Nullable String lowerCase(@Nullable String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static int port(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /**
     * Fails if more than one way of setting the {@code Authorization} header is configured.
     *
     * @param configuration The Spring Cloud Config client configuration
     * @throws ConfigurationException if Basic authentication, a bearer token or an {@code Authorization} header are combined
     */
    public static void validateAuthorization(SpringCloudClientConfiguration configuration) {
        List<String> configured = new ArrayList<>(3);
        if (configuration.getUsername().isPresent() || configuration.getPassword().isPresent()) {
            configured.add("'" + SpringCloudClientConfiguration.PREFIX + ".username'/'" + SpringCloudClientConfiguration.PREFIX + ".password'");
        }
        if (configuration.getBearerToken().isPresent()) {
            configured.add("'" + SpringCloudClientConfiguration.PREFIX + ".bearer-token'");
        }
        if (configuration.getHeaders().keySet().stream().anyMatch(HttpHeaders.AUTHORIZATION::equalsIgnoreCase)) {
            configured.add("'" + SpringCloudClientConfiguration.PREFIX + ".headers.authorization'");
        }
        if (configured.size() > 1) {
            throw new ConfigurationException("Only one of '" + SpringCloudClientConfiguration.PREFIX + ".username'/'password', '"
                + SpringCloudClientConfiguration.PREFIX + ".bearer-token' or '" + SpringCloudClientConfiguration.PREFIX
                + ".headers.authorization' may be configured for the Spring Cloud Config Server, but found: " + String.join(" and ", configured));
        }
    }
}
