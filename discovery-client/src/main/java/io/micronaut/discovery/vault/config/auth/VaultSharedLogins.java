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

import io.micronaut.core.annotation.Internal;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The Vault logins shared, while they are in progress and then until the lease of their token ends, by the token
 * suppliers that log in with the same credentials. The configuration imports of the bootstrap and application contexts
 * each create their own supplier, and logging in a second time would fail with single-use credentials such as an
 * AppRole secret ID.
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
public final class VaultSharedLogins {

    private static final Map<Object, SharedLogin> LOGINS = new ConcurrentHashMap<>();
    // the duration Reactor caches a value for without scheduling its eviction
    private static final Duration CACHED_FOREVER = Duration.ofMillis(Long.MAX_VALUE);

    private VaultSharedLogins() {
    }

    /**
     * Forget all the shared logins, so that the next suppliers log in again.
     */
    public static void clear() {
        LOGINS.clear();
    }

    /**
     * Returns the token of the shared login with the given key, logging in if there is none or if its lease ended.
     * Concurrent callers share the login in progress.
     *
     * @param key   The key identifying the Vault server, the auth method and the credentials
     * @param login Logs in
     * @return The token
     */
    static Mono<String> token(Object key, Supplier<Mono<AbstractVaultLoginTokenSupplier.LeasedToken>> login) {
        // the logins of other keys are evicted too, so that rotated credentials do not stay in the map
        LOGINS.values().removeIf(SharedLogin::isExpired);
        return LOGINS.compute(key, (k, existing) ->
            existing != null && !existing.isExpired() ? existing : new SharedLogin(k, login)).token();
    }

    /**
     * @param credential A credential
     * @return The SHA-256 digest of the credential, to identify a login without keeping the credential in its key
     */
    static String digest(String credential) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(credential.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // every Java platform supports SHA-256
            throw new IllegalStateException(e);
        }
    }

    /**
     * Identifies a login request without keeping its credentials: each entry is encoded with the length of its key,
     * of the type of its value and of its value, so that two different requests never have the same encoding.
     *
     * @param body The login request body
     * @return The SHA-256 digest of the encoded request, or {@code null} when a value is neither text, a number nor a
     * boolean, as such a request cannot be identified by its values
     */
    static @Nullable String requestDigest(Map<String, Object> body) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, Object> entry : new TreeMap<>(body).entrySet()) {
            Object value = entry.getValue();
            if (value != null && !(value instanceof CharSequence || value instanceof Number || value instanceof Boolean)) {
                return null;
            }
            append(encoded, entry.getKey());
            append(encoded, value == null ? "" : value.getClass().getName());
            append(encoded, value == null ? "" : value.toString());
        }
        return digest(encoded.toString());
    }

    private static void append(StringBuilder encoded, String part) {
        encoded.append(part.length()).append(':').append(part);
    }

    /**
     * @return The number of shared logins
     */
    static int size() {
        return LOGINS.size();
    }

    /**
     * @return The keys of the shared logins
     */
    static Set<Object> keys() {
        return Set.copyOf(LOGINS.keySet());
    }

    /**
     * @return The number of shared logins that still hold their login, because it is in progress
     */
    static int inProgress() {
        return (int) LOGINS.values().stream().filter(SharedLogin::isInProgress).count();
    }

    /**
     * A login, in progress or completed. It is removed when it fails, so that the next caller logs in again. Once it
     * completed only its token and expiry are kept: the login, and with it the supplier and the Vault client it calls,
     * is released.
     */
    private static final class SharedLogin {
        // the login while it is in progress, shared by the callers, cleared once it completed
        final AtomicReference<@Nullable Mono<String>> inProgress = new AtomicReference<>();
        // set once the login completed, before inProgress is cleared
        volatile @Nullable String completedToken;
        volatile @Nullable Instant expiresAt;

        SharedLogin(Object key, Supplier<Mono<AbstractVaultLoginTokenSupplier.LeasedToken>> login) {
            inProgress.set(Mono.defer(login)
                .doOnNext(this::completed)
                // replays the token to the callers that took the login while it was in progress. Without an expiry,
                // which would schedule a task that keeps the login reachable until the lease ends
                .cache(leased -> CACHED_FOREVER, e -> Duration.ZERO, () -> Duration.ZERO)
                .map(AbstractVaultLoginTokenSupplier.LeasedToken::token)
                .doOnError(e -> LOGINS.remove(key, this)));
        }

        /**
         * @return The token, from the login in progress or the completed one
         */
        Mono<String> token() {
            String completed = completedToken;
            if (completed != null) {
                return Mono.just(completed);
            }
            Mono<String> login = inProgress.get();
            if (login != null) {
                return login;
            }
            // the login completed since the token was read: it sets the token before clearing the login in progress
            return Mono.just(Objects.requireNonNull(completedToken));
        }

        boolean isInProgress() {
            return inProgress.get() != null;
        }

        private void completed(AbstractVaultLoginTokenSupplier.LeasedToken leased) {
            expiresAt = expiry(leased.validity());
            completedToken = leased.token();
            inProgress.set(null);
        }

        boolean isExpired() {
            Instant expiry = expiresAt;
            return expiry != null && !Instant.now().isBefore(expiry);
        }

        private static Instant expiry(Duration validity) {
            try {
                return Instant.now().plus(validity);
            } catch (ArithmeticException | DateTimeException _) {
                // a token that does not expire
                return Instant.MAX;
            }
        }

        @Override
        public String toString() {
            return "SharedLogin[expiresAt=" + expiresAt + "]";
        }
    }
}
