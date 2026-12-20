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
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.runtime.server.EmbeddedServer
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that a required Consul import of a path that is missing at first is retried. Subclasses run with and
 * without the Micronaut Reactor HTTP client, whose result transformer turns a 404 response into an empty result.
 */
abstract class AbstractConsulImportMissingPathSpec extends Specification {

    static final String SPEC_NAME = 'ConsulImportMissingPathSpec'

    @AutoCleanup
    @Shared
    EmbeddedServer consulServer = ApplicationContext.run(EmbeddedServer, ['spec.name': SPEC_NAME])

    @Shared
    MissingConsulKvController controller = consulServer.applicationContext.getBean(MissingConsulKvController)

    void 'a required consul import of a path missing on the first request retries until the path appears'() {
        given: 'Consul answers 404 to the first request'
        controller.missingFor(1)

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?retry-attempts=2&retry-delay=10ms"
        ])

        then: 'the import loads the path once it exists'
        context.getRequiredProperty('message', String) == 'hello'
        controller.calls.get() > 1

        cleanup:
        context?.close()
    }

    @Controller('/v1')
    @Requires(property = 'spec.name', value = SPEC_NAME)
    static class MissingConsulKvController {

        final AtomicInteger calls = new AtomicInteger()
        volatile int missingCalls

        void missingFor(int missingCalls) {
            this.missingCalls = missingCalls
            calls.set(0)
        }

        @Get(uri = '/kv/{+key}', produces = MediaType.APPLICATION_JSON)
        HttpResponse<String> readValues(String key) {
            if (calls.incrementAndGet() <= missingCalls) {
                return HttpResponse.notFound()
            }
            String value = Base64.encoder.encodeToString('hello'.bytes)
            HttpResponse.ok('[{"Key":"config/application/message","Value":"' + value + '"}]'.toString())
        }
    }
}
