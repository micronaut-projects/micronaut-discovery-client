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
package io.micronaut.discovery.vault.config.auth

import io.micronaut.discovery.vault.config.VaultClientConfiguration
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies how the token suppliers of different application contexts share their Vault logins.
 */
class VaultSharedLoginsSpec extends Specification {

    private static final String VAULT_URI = 'http://localhost:8200'

    AtomicInteger logins = new AtomicInteger()

    void setup() {
        VaultSharedLogins.clear()
    }

    void cleanup() {
        VaultSharedLogins.clear()
    }

    void 'two suppliers with the same single-use credentials subscribing concurrently share one login'() {
        given: 'a login Vault has not answered yet'
        Sinks.One<VaultLoginResponse> response = Sinks.one()
        VaultAuthHttpClient client = authClient { response.asMono() }
        AppRoleVaultTokenSupplier first = supplier(client, 'secret-1')
        AppRoleVaultTokenSupplier second = supplier(client, 'secret-1')

        when: 'both suppliers request a token before Vault answers'
        CompletableFuture<String> firstToken = Mono.from(first.token).toFuture()
        CompletableFuture<String> secondToken = Mono.from(second.token).toFuture()
        response.tryEmitValue(loginResponse('token-1', 3600))

        then: 'both get the token of a single login'
        firstToken.get(5, TimeUnit.SECONDS) == 'token-1'
        secondToken.get(5, TimeUnit.SECONDS) == 'token-1'
        logins.get() == 1
    }

    void 'the expired logins of rotated credentials are evicted by the logins of other credentials'() {
        given: 'tokens with a lease of one second'
        VaultAuthHttpClient client = authClient { Mono.just(loginResponse('token', 1)) }

        when: 'the secret ID is rotated twice'
        ['secret-1', 'secret-2', 'secret-3'].each { Mono.from(supplier(client, it).token).block() }

        then:
        VaultSharedLogins.size() == 3

        when: 'their leases end, and the next rotated secret ID logs in'
        Thread.sleep(1100)
        Mono.from(supplier(client, 'secret-4').token).block()

        then: 'only its login is kept'
        VaultSharedLogins.size() == 1
    }

    void 'a completed shared login keeps its token and releases its login'() {
        given: 'a login Vault has not answered yet'
        Sinks.One<VaultLoginResponse> response = Sinks.one()
        VaultAuthHttpClient client = authClient { response.asMono() }
        CompletableFuture<String> token = Mono.from(supplier(client, 'secret-1').token).toFuture()

        expect: 'the login in progress is held, so that the callers share it'
        VaultSharedLogins.inProgress() == 1

        when: 'Vault answers'
        response.tryEmitValue(loginResponse('token-1', 3600))

        then: 'only the token is kept: the login, and the supplier and client it calls, are released'
        token.get(5, TimeUnit.SECONDS) == 'token-1'
        VaultSharedLogins.size() == 1
        VaultSharedLogins.inProgress() == 0

        and: 'another supplier with the same credentials gets the token without logging in again'
        Mono.from(supplier(client, 'secret-1').token).block() == 'token-1'
        logins.get() == 1
    }

    void 'a shared AppRole login keeps neither the role ID nor the secret ID'() {
        given:
        VaultAuthHttpClient client = authClient { Mono.just(loginResponse('token-1', 3600)) }

        when:
        Mono.from(supplier(client, 'secret-1').token).block()

        then: 'the login is shared under a key that holds neither credential'
        VaultSharedLogins.size() == 1
        String key = VaultSharedLogins.keys().first().toString()
        !key.contains('secret-1')
        !key.contains('role-id-1')

        and: 'a supplier with another secret ID still logs in on its own'
        Mono.from(supplier(client, 'secret-2').token).block() == 'token-1'
        logins.get() == 2
    }

    private VaultAuthHttpClient authClient(Closure<Mono<VaultLoginResponse>> answer) {
        Stub(VaultAuthHttpClient) {
            login(_, _) >> {
                logins.incrementAndGet()
                answer.call()
            }
        }
    }

    private static AppRoleVaultTokenSupplier supplier(VaultAuthHttpClient client, String secretId) {
        VaultClientConfiguration.VaultClientAppRoleConfiguration configuration = new VaultClientConfiguration.VaultClientAppRoleConfiguration()
        configuration.roleId = 'role-id-1'
        configuration.secretId = secretId
        new AppRoleVaultTokenSupplier(client, configuration, VAULT_URI, null)
    }

    private static VaultLoginResponse loginResponse(String token, long leaseSeconds) {
        new VaultLoginResponse(new VaultLoginResponse.Auth(token, leaseSeconds, false, null))
    }
}
