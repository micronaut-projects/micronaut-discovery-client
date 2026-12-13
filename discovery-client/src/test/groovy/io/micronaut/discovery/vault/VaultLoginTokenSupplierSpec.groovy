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
package io.micronaut.discovery.vault

import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.discovery.vault.config.auth.AbstractVaultLoginTokenSupplier
import io.micronaut.discovery.vault.config.auth.VaultAuthHttpClient
import io.micronaut.discovery.vault.config.auth.VaultLoginResponse
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VaultLoginTokenSupplierSpec extends Specification {

    void 'overlapping token requests share one login'() {
        given: 'an auth method whose credentials can be used once'
        SingleUseAuthClient client = new SingleUseAuthClient()
        TestTokenSupplier supplier = new TestTokenSupplier(client)

        when: 'two callers request a token while the login is in progress'
        def tokens = Mono.zip(Mono.from(supplier.getToken()), Mono.from(supplier.getToken())).block(Duration.ofSeconds(10))

        then:
        tokens.t1 == 'token-1'
        tokens.t2 == 'token-1'
        client.logins.get() == 1

        and: 'later callers reuse the token'
        Mono.from(supplier.getToken()).block() == 'token-1'
        client.logins.get() == 1
    }

    void 'callers racing a login that completes never log in twice'() {
        given: 'logins that complete at once on another thread, so a caller may read no token just before one completes'
        int callers = 8
        ExecutorService executor = Executors.newFixedThreadPool(callers)

        when:
        List<Integer> loginsPerRound = (1..200).collect {
            InstantSingleUseAuthClient client = new InstantSingleUseAuthClient()
            TestTokenSupplier supplier = new TestTokenSupplier(client)
            CyclicBarrier start = new CyclicBarrier(callers)
            List<Future<String>> tokens = (1..callers).collect {
                executor.submit({
                    start.await()
                    Mono.from(supplier.getToken()).block(Duration.ofSeconds(10))
                } as Callable<String>)
            }
            assert tokens*.get().every { it == 'token-1' }
            client.logins.get()
        }

        then: 'every caller of every round got the token of a single login'
        loginsPerRound.every { it == 1 }

        cleanup:
        executor.shutdownNow()
    }

    void 'a failed login is retried by the next caller'() {
        given:
        FailingOnceAuthClient client = new FailingOnceAuthClient()
        TestTokenSupplier supplier = new TestTokenSupplier(client)

        when:
        Mono.from(supplier.getToken()).block()

        then:
        thrown(ConfigurationException)

        when:
        String token = Mono.from(supplier.getToken()).block()

        then:
        token == 'token-2'
        client.logins.get() == 2
    }

    void 'a shared login is only reused by suppliers that send the same credentials, read once per login'() {
        given: 'suppliers sharing logins by the same key that read their credentials when they log in'
        String key = UUID.randomUUID().toString()
        EchoAuthClient client = new EchoAuthClient()
        SharingTokenSupplier first = new SharingTokenSupplier(client, key, 'credential-a')
        SharingTokenSupplier rotated = new SharingTokenSupplier(client, key, 'credential-b')
        SharingTokenSupplier same = new SharingTokenSupplier(client, key, 'credential-a')

        when:
        String firstToken = Mono.from(first.token).block()
        String rotatedToken = Mono.from(rotated.token).block()
        String sameToken = Mono.from(same.token).block()

        then: 'each login is made with the credentials its key was computed from'
        firstToken == 'token-for-credential-a'
        rotatedToken == 'token-for-credential-b'
        sameToken == 'token-for-credential-a'
        client.logins.get() == 2
        [first, rotated, same]*.bodyReads*.get() == [1, 1, 1]
    }

    static class SharingTokenSupplier extends TestTokenSupplier {
        final String key
        final String credential
        final AtomicInteger bodyReads = new AtomicInteger()

        SharingTokenSupplier(VaultAuthHttpClient client, String key, String credential) {
            super(client)
            this.key = key
            this.credential = credential
        }

        @Override
        protected Object getSharedLoginKey() {
            key
        }

        @Override
        protected Map<String, Object> getLoginBody() {
            bodyReads.incrementAndGet()
            [jwt: credential]
        }
    }

    static class EchoAuthClient implements VaultAuthHttpClient {
        final AtomicInteger logins = new AtomicInteger()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.fromCallable {
                logins.incrementAndGet()
                response("token-for-${body.jwt}")
            }
        }
    }

    void 'requests that print the same are not shared, and requests with structured values are never shared'() {
        given: 'suppliers sharing logins by the same key'
        String key = UUID.randomUUID().toString()
        CountingAuthClient client = new CountingAuthClient()

        when: 'two requests that print the same log in'
        String first = Mono.from(new BodyTokenSupplier(client, key, [a: 'x, b=y']).token).block()
        String second = Mono.from(new BodyTokenSupplier(client, key, [a: 'x', b: 'y']).token).block()

        then: 'each logs in itself'
        first != second
        client.logins.get() == 2

        when: 'two suppliers send a request with a structured value'
        String third = Mono.from(new BodyTokenSupplier(client, key, [claims: [role: 'r']]).token).block()
        String fourth = Mono.from(new BodyTokenSupplier(client, key, [claims: [role: 'r']]).token).block()

        then: 'the login is not shared'
        third != fourth
        client.logins.get() == 4
    }

    static class BodyTokenSupplier extends TestTokenSupplier {
        final String key
        final Map<String, Object> body

        BodyTokenSupplier(VaultAuthHttpClient client, String key, Map<String, Object> body) {
            super(client)
            this.key = key
            this.body = body
        }

        @Override
        protected Object getSharedLoginKey() {
            key
        }

        @Override
        protected Map<String, Object> getLoginBody() {
            body
        }
    }

    static class CountingAuthClient implements VaultAuthHttpClient {
        final AtomicInteger logins = new AtomicInteger()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.fromCallable { response("token-${logins.incrementAndGet()}") }
        }
    }

    void 'a login request that cannot be shared is read once per login, and again after its lease ends'() {
        given: 'a supplier sharing logins by key, whose structured request hands out each credential once'
        ShortLeaseAuthClient client = new ShortLeaseAuthClient()
        OnceBodyTokenSupplier supplier = new OnceBodyTokenSupplier(client, UUID.randomUUID().toString())

        when: 'the token is requested twice'
        String first = Mono.from(supplier.token).block()
        String again = Mono.from(supplier.token).block()

        then: 'one login sends the only request read'
        first == again
        supplier.reads.get() == 1
        client.bodies == [[claims: [credential: 'credential-1']]]

        when: 'the token is requested after its lease ends'
        Thread.sleep(1000)
        String renewed = Mono.from(supplier.token).block()

        then: 'the next login reads a fresh request'
        renewed != first
        supplier.reads.get() == 2
        client.bodies == [[claims: [credential: 'credential-1']], [claims: [credential: 'credential-2']]]
    }

    void 'overlapping first callers of a login that cannot be shared read its request once and receive the same token'() {
        given: 'a supplier whose structured request is slow to read and hands out each credential once'
        ShortLeaseAuthClient client = new ShortLeaseAuthClient()
        OnceBodyTokenSupplier supplier = new OnceBodyTokenSupplier(client, UUID.randomUUID().toString()) {
            @Override
            protected Map<String, Object> getLoginBody() {
                Thread.sleep(300)
                super.getLoginBody()
            }
        }
        CyclicBarrier start = new CyclicBarrier(2)
        ExecutorService executor = Executors.newFixedThreadPool(2)

        when: 'two callers request the token at the same time'
        List<Future<String>> tokens = (1..2).collect {
            executor.submit({ start.await(); Mono.from(supplier.token).block() } as Callable<String>)
        }
        List<String> received = tokens*.get(10, TimeUnit.SECONDS)

        then: 'the request is read once and both receive the token of its login'
        supplier.reads.get() == 1
        client.bodies.size() == 1
        received[0] == received[1]

        cleanup:
        executor.shutdownNow()
    }

    static class OnceBodyTokenSupplier extends TestTokenSupplier {
        final String key
        final AtomicInteger reads = new AtomicInteger()

        OnceBodyTokenSupplier(VaultAuthHttpClient client, String key) {
            super(client)
            this.key = key
        }

        @Override
        protected Object getSharedLoginKey() {
            key
        }

        @Override
        protected Map<String, Object> getLoginBody() {
            [claims: [credential: "credential-${reads.incrementAndGet()}".toString()]]
        }
    }

    static class ShortLeaseAuthClient implements VaultAuthHttpClient {
        final List<Map<String, Object>> bodies = new CopyOnWriteArrayList<>()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.fromCallable {
                bodies.add(body)
                // a lease of a second, used for most of it
                new VaultLoginResponse(new VaultLoginResponse.Auth("token-${bodies.size()}".toString(), 1, true, ['default']))
            }
        }
    }

    static class TestTokenSupplier extends AbstractVaultLoginTokenSupplier {
        TestTokenSupplier(VaultAuthHttpClient client) {
            super(client)
        }

        @Override
        protected String getMethodName() {
            'test'
        }

        @Override
        protected String getMountPath() {
            'test'
        }

        @Override
        protected Map<String, Object> getLoginBody() {
            [secret_id: 'single-use']
        }
    }

    static class SingleUseAuthClient implements VaultAuthHttpClient {
        final AtomicInteger logins = new AtomicInteger()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.defer {
                int login = logins.incrementAndGet()
                login == 1
                        ? Mono.delay(Duration.ofMillis(300)).map { response("token-$login") }
                        : Mono.error(new IllegalStateException('invalid secret id'))
            }
        }
    }

    static class InstantSingleUseAuthClient implements VaultAuthHttpClient {
        final AtomicInteger logins = new AtomicInteger()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.fromCallable {
                int login = logins.incrementAndGet()
                if (login != 1) {
                    throw new IllegalStateException('invalid secret id')
                }
                response("token-$login")
            }.subscribeOn(Schedulers.parallel())
        }
    }

    static class FailingOnceAuthClient implements VaultAuthHttpClient {
        final AtomicInteger logins = new AtomicInteger()

        @Override
        Publisher<VaultLoginResponse> login(String mountPath, Map<String, Object> body) {
            Mono.defer {
                int login = logins.incrementAndGet()
                login == 1 ? Mono.error(new IllegalStateException('Vault unavailable')) : Mono.just(response("token-$login"))
            }
        }
    }

    private static VaultLoginResponse response(String token) {
        new VaultLoginResponse(new VaultLoginResponse.Auth(token, 3600, true, ['default']))
    }
}
