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

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Vault tokens obtained by a login, shared until their lease ends by the token suppliers that log in with the same
 * credentials. The configuration imports of the bootstrap and application contexts each create their own supplier,
 * and logging in a second time would fail with single-use credentials such as an AppRole secret ID.
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
public final class VaultSharedLogins {

    private static final Map<Object, SharedToken> TOKENS = new ConcurrentHashMap<>();

    private VaultSharedLogins() {
    }

    /**
     * Forget all the shared tokens, so that the next suppliers log in again.
     */
    public static void clear() {
        TOKENS.clear();
    }

    static @Nullable String get(Object key) {
        SharedToken shared = TOKENS.get(key);
        if (shared == null) {
            return null;
        }
        if (shared.expiresAt() != null && !Instant.now().isBefore(shared.expiresAt())) {
            TOKENS.remove(key, shared);
            return null;
        }
        return shared.token();
    }

    static void put(Object key, String token, Duration validity) {
        Instant expiresAt;
        try {
            expiresAt = Instant.now().plus(validity);
        } catch (ArithmeticException | java.time.DateTimeException e) {
            // a token that does not expire
            expiresAt = null;
        }
        TOKENS.put(key, new SharedToken(token, expiresAt));
    }

    private record SharedToken(String token, @Nullable Instant expiresAt) {

        @Override
        public String toString() {
            return "SharedToken[expiresAt=" + expiresAt + "]";
        }
    }
}
