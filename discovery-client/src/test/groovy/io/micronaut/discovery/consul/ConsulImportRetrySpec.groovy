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
package io.micronaut.discovery.consul

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.server.EmbeddedServer
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import java.util.concurrent.atomic.AtomicInteger

class ConsulImportRetrySpec extends Specification {

    // the Consul client retries a failing read, a 404 included, three times within an import attempt
    private static final int REQUESTS_PER_ATTEMPT = 4

    @AutoCleanup
    @Shared
    EmbeddedServer consulServer = ApplicationContext.run(EmbeddedServer, ['spec.name': 'ConsulImportRetrySpec'])

    @Shared
    FlakyConsulKvController controller = consulServer.applicationContext.getBean(FlakyConsulKvController)

    void 'consul import retries using the retry options of the import URI'() {
        given: 'Consul fails more often than the Consul client retries on its own'
        controller.reset(5)

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?retry-attempts=2&retry-delay=10ms&retry-multiplier=2.0&retry-max-delay=5s&retry-jitter=0.1"
        ])

        then:
        context.getRequiredProperty('message', String) == 'hello'
        controller.calls.get() > 5

        cleanup:
        context?.close()
    }

    void 'consul import fails startup with the server error once the retry attempts are exhausted'() {
        given:
        controller.reset(Integer.MAX_VALUE)

        when: 'the import is attempted once and retried once'
        ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?retry-attempts=1&retry-delay=10ms"
        ])

        then: 'the server error of the last attempt fails the startup'
        Throwable e = thrown()
        causes(e).any { it instanceof HttpClientResponseException && it.status == HttpStatus.INTERNAL_SERVER_ERROR }

        and: 'each of the two attempts sends the request and the retries of the Consul client'
        controller.calls.get() == 2 * REQUESTS_PER_ATTEMPT
    }

    void 'optional consul import of a missing path is skipped'() {
        given: 'Consul answers 404 for a KV prefix that does not exist'
        controller.notFound()

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "optional:consul://localhost:${consulServer.port}/config/missing"
        ])

        then: 'the application starts without the configuration'
        controller.calls.get() > 0
        !context.containsProperty('message')

        cleanup:
        context?.close()
    }

    void 'a required consul import of a path missing on the first attempt retries until the path appears'() {
        given: 'Consul answers 404 to every request of the first import attempt'
        controller.missingFor(REQUESTS_PER_ATTEMPT)

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?retry-attempts=1&retry-delay=10ms"
        ])

        then: 'the import is retried, and loads the path once it exists'
        context.getRequiredProperty('message', String) == 'hello'
        controller.calls.get() > REQUESTS_PER_ATTEMPT

        cleanup:
        context?.close()
    }

    void 'consul import URI resolves the host and port placeholders of the migrated defaultZone'() {
        given:
        controller.reset(0)

        when: 'the agent address comes from CONSUL_HOST and CONSUL_PORT, as in the legacy defaultZone'
        ApplicationContext context = ApplicationContext.run([
            'CONSUL_HOST'            : 'localhost',
            'CONSUL_PORT'            : consulServer.port,
            'micronaut.config.import': 'consul://${CONSUL_HOST:localhost}:${CONSUL_PORT:8500}/config/application?retry-attempts=1'
        ])

        then:
        context.getRequiredProperty('message', String) == 'hello'

        cleanup:
        context?.close()
    }

    private static List<Throwable> causes(Throwable e) {
        List<Throwable> causes = []
        while (e != null && !causes.contains(e)) {
            causes << e
            e = e.cause
        }
        causes
    }

    @Controller('/v1')
    @Requires(property = 'spec.name', value = 'ConsulImportRetrySpec')
    static class FlakyConsulKvController {

        final AtomicInteger calls = new AtomicInteger()
        volatile int failures

        volatile boolean notFound
        volatile int missingCalls

        void reset(int failures) {
            this.failures = failures
            this.notFound = false
            this.missingCalls = 0
            calls.set(0)
        }

        void notFound() {
            reset(0)
            this.notFound = true
        }

        void missingFor(int missingCalls) {
            reset(0)
            this.missingCalls = missingCalls
        }

        @Get(uri = '/kv/{+key}', produces = MediaType.APPLICATION_JSON)
        HttpResponse<String> readValues(String key) {
            int call = calls.incrementAndGet()
            if (notFound || call <= missingCalls) {
                return HttpResponse.notFound()
            }
            if (call <= failures) {
                return HttpResponse.serverError()
            }
            String value = Base64.encoder.encodeToString('hello'.bytes)
            HttpResponse.ok('[{"Key":"config/application/message","Value":"' + value + '"}]'.toString())
        }
    }
}
