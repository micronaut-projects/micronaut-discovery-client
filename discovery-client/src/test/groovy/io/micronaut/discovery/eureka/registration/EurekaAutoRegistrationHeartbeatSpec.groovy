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
package io.micronaut.discovery.eureka.registration

import io.micronaut.context.ApplicationContext
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.ServiceInstanceIdGenerator
import io.micronaut.discovery.eureka.EurekaConfiguration
import io.micronaut.discovery.eureka.client.v2.EurekaClient
import io.micronaut.discovery.eureka.client.v2.InstanceInfo
import io.micronaut.health.HealthStatus
import io.micronaut.health.HeartbeatConfiguration
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.exceptions.HttpClientResponseException
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies how {@link EurekaAutoRegistration} reacts to the outcome of a heartbeat, without a Eureka server.
 */
class EurekaAutoRegistrationHeartbeatSpec extends Specification {

    private static final String SERVICE_NAME = 'test-eureka-heartbeat'

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name'     : SERVICE_NAME,
            'eureka.client.host'             : 'localhost',
            'eureka.client.port'             : 8761,
            'eureka.client.discovery.enabled': false,
            // the registration configuration reads the server port, which must not be random before the server starts
            'micronaut.server.port'          : 8080,
    ])

    ServiceInstance instance = ServiceInstance.of(SERVICE_NAME, new URL('http://localhost:8080'))
    int registrations = 0

    void 'a heartbeat answered with #description re-registers the service'() {
        given:
        EurekaAutoRegistration autoRegistration = autoRegistration(heartbeatResult)

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        registrations == 1

        where:
        description     | heartbeatResult
        'an empty body' | Mono.empty()
        'a 404'         | Mono.error(new HttpClientResponseException('Not Found', HttpResponse.notFound()))
    }

    void 'a heartbeat answered with #description does not re-register the service'() {
        given:
        EurekaAutoRegistration autoRegistration = autoRegistration(heartbeatResult)

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        registrations == 0

        where:
        description       | heartbeatResult
        'a 200'           | Mono.just(HttpStatus.OK)
        'a 500'           | Mono.error(new HttpClientResponseException('Internal Server Error', HttpResponse.serverError()))
        'a generic error' | Mono.error(new IOException('Connection refused'))
    }

    void 'a heartbeat answered with #description after the de-registration does not register the instance again'() {
        given:
        Sinks.One<HttpStatus> heartbeat = Sinks.one()
        EurekaAutoRegistration autoRegistration = autoRegistration(heartbeat.asMono())

        when: 'a heartbeat is sent, then the instance de-registers before Eureka answers'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.deregister(instance)

        and: 'Eureka answers that it does not know the instance'
        answer(heartbeat)

        then:
        registrations == 0

        when: 'the instance registers again, for example after a restart'
        autoRegistration.register(instance)

        then:
        registrations == 1

        where:
        description     | answer
        'an empty body' | { Sinks.One<HttpStatus> sink -> sink.tryEmitEmpty() }
        'a 404'         | { Sinks.One<HttpStatus> sink -> sink.tryEmitError(new HttpClientResponseException('Not Found', HttpResponse.notFound())) }
    }

    void 'a de-registration waits for a re-registration Eureka has not answered yet'() {
        given: 'a heartbeat Eureka does not acknowledge, and a re-registration Eureka answers late'
        List<String> events = new CopyOnWriteArrayList<>()
        EurekaAutoRegistration autoRegistration = autoRegistration(Mono.empty(),
                Mono.delay(Duration.ofMillis(300)).thenReturn(HttpStatus.NO_CONTENT).doOnSuccess { events << 'registered' },
                events)

        when: 'the instance de-registers while the re-registration is in flight'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.deregister(instance)

        then: 'the de-registration is sent once Eureka answered the re-registration, so it is not undone by it'
        new PollingConditions(timeout: 5).eventually {
            assert events == ['registered', 'deregister']
        }
        registrations == 1
    }

    void 'a de-registration waits for overlapping re-registrations that Eureka answers in reverse order'() {
        given: 'heartbeats Eureka does not acknowledge, and a first re-registration Eureka answers after the second'
        List<String> events = new CopyOnWriteArrayList<>()
        EurekaAutoRegistration autoRegistration = autoRegistration(Mono.empty(),
                [Mono.delay(Duration.ofMillis(600)).thenReturn(HttpStatus.NO_CONTENT).doOnSuccess { events << 'registered first' },
                 Mono.delay(Duration.ofMillis(100)).thenReturn(HttpStatus.NO_CONTENT).doOnSuccess { events << 'registered second' }],
                events)

        when: 'the instance de-registers while both re-registrations are in flight'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.deregister(instance)

        then: 'the de-registration is sent once Eureka answered both, so neither undoes it'
        new PollingConditions(timeout: 5).eventually {
            assert events == ['registered second', 'registered first', 'deregister']
        }
        registrations == 2
    }

    private EurekaAutoRegistration autoRegistration(Publisher<HttpStatus> heartbeatResult,
                                                    Object registerResult = Mono.just(HttpStatus.NO_CONTENT),
                                                    List<String> events = []) {
        EurekaClient eurekaClient = Stub(EurekaClient) {
            heartbeat(_, _) >> heartbeatResult
            updateStatus(_, _, _ as InstanceInfo.Status) >> Mono.just(HttpStatus.OK)
            deregister(_, _) >> Mono.fromCallable { events << 'deregister'; HttpStatus.OK }
            register(_, _ as InstanceInfo) >> {
                registrations++
                registerResult instanceof List ? registerResult.remove(0) : registerResult
            }
        }
        EurekaAutoRegistration autoRegistration = new EurekaAutoRegistration(
                context.environment,
                eurekaClient,
                context.getBean(EurekaConfiguration),
                context.getBean(HeartbeatConfiguration),
                context.getBean(ServiceInstanceIdGenerator))
        autoRegistration.@registered.set(true)
        autoRegistration
    }
}
