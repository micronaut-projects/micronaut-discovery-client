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

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
            existing != null && !existing.isExpired() ? existing : new SharedLogin(k, login)).token;
    }

    /**
     * @return The number of shared logins
     */
    static int size() {
        return LOGINS.size();
    }

    /**
     * A login, in progress or completed. It is removed when it fails, so that the next caller logs in again.
     */
    private static final class SharedLogin {
        final Mono<String> token;
        // set once the login completed, guarded by its volatility
        volatile @Nullable Instant expiresAt;

        SharedLogin(Object key, Supplier<Mono<AbstractVaultLoginTokenSupplier.LeasedToken>> login) {
            this.token = Mono.defer(login)
                .doOnNext(leased -> expiresAt = expiry(leased.validity()))
                .cache(AbstractVaultLoginTokenSupplier.LeasedToken::validity, e -> Duration.ZERO, () -> Duration.ZERO)
                .map(AbstractVaultLoginTokenSupplier.LeasedToken::token)
                .doOnError(e -> LOGINS.remove(key, this));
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
