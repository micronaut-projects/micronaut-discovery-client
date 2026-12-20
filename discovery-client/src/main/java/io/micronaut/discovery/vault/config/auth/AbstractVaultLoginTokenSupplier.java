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
package io.micronaut.discovery.vault.config.auth;

import io.micronaut.context.exceptions.ConfigurationException;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Base class for token suppliers that log in to a Vault auth method with {@code POST /v1/auth/{path}/login}.
 *
 * <p>The client token returned by a successful login is reused until its lease ends, and concurrent callers share a
 * login in progress. Leases are not renewed: once the lease has ended the next caller logs in again.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
public abstract class AbstractVaultLoginTokenSupplier implements VaultTokenSupplier {

    private static final Logger LOG = LoggerFactory.getLogger(AbstractVaultLoginTokenSupplier.class);
    private static final String AUTH_PREFIX = "auth/";
    // Reactor caches a value without expiry for this duration
    private static final Duration NO_EXPIRY = Duration.ofMillis(Long.MAX_VALUE);
    private static final Duration MAX_EXPIRY_MARGIN = Duration.ofSeconds(30);

    private final VaultAuthHttpClient authClient;
    /**
     * The login shared by all callers: in progress, or completed and replaying its token until its lease ends. It is
     * only cleared when the login fails, so that the next caller logs in again.
     */
    private final AtomicReference<@Nullable Mono<String>> sharedLogin = new AtomicReference<>();
    private final Object firstLoginLock = new Object();

    /**
     * @param authClient The client used to call the Vault login endpoint
     */
    protected AbstractVaultLoginTokenSupplier(VaultAuthHttpClient authClient) {
        this.authClient = authClient;
    }

    @Override
    public final Publisher<String> getToken() {
        return Mono.defer(() -> {
            Mono<String> current = sharedLogin.get();
            if (current != null) {
                return current;
            }
            // the first callers read the body one at a time: a caller that finds a login installed meanwhile uses it
            // instead of reading the body again, which could consume a single-use credential
            synchronized (firstLoginLock) {
                return firstLogin();
            }
        });
    }

    private Mono<String> firstLogin() {
        Mono<String> current = sharedLogin.get();
        if (current != null) {
            return current;
        }
        // the request built to identify the login is sent by the first login, so the body is read once
        AtomicReference<@Nullable Map<String, Object>> firstBody = new AtomicReference<>();
        Object sharedKey = getSharedLoginKey();
        if (sharedKey != null) {
            // shared by key, also while in progress, with the suppliers of the other contexts. The login request
            // is built once and identifies the login with the key, so that a login is only shared with the suppliers
            // that send the same credentials, also when they are read from a file that changes in between
            Map<String, Object> body = getLoginBody();
            String request = VaultSharedLogins.requestDigest(body);
            if (request != null) {
                return VaultSharedLogins.token(Arrays.asList(sharedKey, request), () -> login(body));
            }
            // a request that cannot be identified, for example with structured values, is only shared by the
            // callers of this supplier
            firstBody.set(body);
        }
        // callers share one login: a second login could consume single-use credentials such as an AppRole
        // secret ID. A successful login stays shared and replays its token until its lease ends, then the next
        // login reads the body again.
        AtomicReference<Mono<String>> self = new AtomicReference<>();
        Mono<String> login = Mono.defer(() -> {
                Map<String, Object> body = firstBody.getAndSet(null);
                return login(body != null ? body : getLoginBody());
            })
            .cache(LeasedToken::validity, e -> Duration.ZERO, () -> Duration.ZERO)
            .map(LeasedToken::token)
            .doOnError(e -> sharedLogin.compareAndSet(self.get(), null));
        self.set(login);
        Mono<String> winner = sharedLogin.compareAndExchange(null, login);
        return winner != null ? winner : login;
    }

    /**
     * @return The name of the auth method, used in log and error messages
     */
    protected abstract String getMethodName();

    /**
     * @return The path the auth method is mounted at, without the {@code auth/} prefix
     */
    protected abstract String getMountPath();

    /**
     * Build the login request body. Called on every login attempt.
     *
     * @return The login request body
     * @throws ConfigurationException If the authentication method is not configured correctly
     */
    protected abstract Map<String, Object> getLoginBody();

    /**
     * Identifies the login, so that the token it returned is reused, until its lease ends, by the other suppliers
     * that log in with the same credentials to the same Vault server, for example the suppliers of the bootstrap and
     * application contexts. The default is {@code null}: the token is only reused by this supplier.
     *
     * @return The key identifying the Vault server, the auth method and the credentials, or {@code null}
     */
    protected @Nullable Object getSharedLoginKey() {
        return null;
    }

    private Mono<LeasedToken> login(Map<String, Object> body) {
        String mountPath = normalizeMountPath(getMountPath());
        String endpoint = AUTH_PREFIX + mountPath + "/login";
        if (LOG.isDebugEnabled()) {
            LOG.debug("Logging in to Vault using {} authentication at [{}]", getMethodName(), endpoint);
        }
        return Mono.from(authClient.login(mountPath, body))
            .onErrorMap(t -> new ConfigurationException("Vault " + getMethodName() + " login at [" + endpoint + "] failed: " + t.getMessage(), t))
            .switchIfEmpty(Mono.error(() -> missingToken(endpoint)))
            .map(response -> {
                VaultLoginResponse.Auth auth = response.auth();
                String clientToken = auth != null ? auth.clientToken() : null;
                if (clientToken == null || clientToken.isBlank()) {
                    throw missingToken(endpoint);
                }
                return new LeasedToken(clientToken, validity(auth.leaseDuration()));
            });
    }

    /**
     * The token is used until shortly before the end of its lease, so that it does not expire during a request.
     * A lease duration of zero is a token that does not expire.
     */
    static Duration validity(long leaseDurationSeconds) {
        if (leaseDurationSeconds <= 0) {
            return NO_EXPIRY;
        }
        Duration lease = Duration.ofSeconds(leaseDurationSeconds);
        Duration margin = lease.dividedBy(10);
        if (margin.compareTo(MAX_EXPIRY_MARGIN) > 0) {
            margin = MAX_EXPIRY_MARGIN;
        }
        return lease.minus(margin);
    }

    private ConfigurationException missingToken(String endpoint) {
        return new ConfigurationException("Vault " + getMethodName() + " login at [" + endpoint + "] did not return a client token");
    }

    private static String normalizeMountPath(String path) {
        String normalized = path.strip();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.startsWith(AUTH_PREFIX)) {
            normalized = normalized.substring(AUTH_PREFIX.length());
        }
        return normalized;
    }

    /**
     * A client token and how long it can be used.
     *
     * @param token The client token
     * @param validity How long the token can be used
     */
    record LeasedToken(String token, Duration validity) {

        @Override
        public String toString() {
            return "LeasedToken[validity=" + validity + "]";
        }
    }
}
