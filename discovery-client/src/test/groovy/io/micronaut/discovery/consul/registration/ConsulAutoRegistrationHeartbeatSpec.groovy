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
package io.micronaut.discovery.consul.registration

import io.micronaut.context.ApplicationContext
import io.micronaut.core.convert.value.ConvertibleValues
import io.micronaut.runtime.ApplicationConfiguration
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.discovery.EmbeddedServerInstance
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.ServiceInstanceIdGenerator
import io.micronaut.discovery.consul.ConsulConfiguration
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.discovery.consul.client.v1.ConsulNewServiceEntry
import io.micronaut.discovery.consul.client.v1.ConsulServiceEntry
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
 * Verifies how {@link ConsulAutoRegistration} reacts to the outcome of a TTL heartbeat, without a Consul server.
 */
class ConsulAutoRegistrationHeartbeatSpec extends Specification {

    private static final String SERVICE_NAME = 'test-heartbeat'

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name': SERVICE_NAME,
            'consul.client.host'        : 'localhost',
            'consul.client.port'        : 8500,
    ])

    ServiceInstance instance = ServiceInstance.of(SERVICE_NAME, new URL('http://localhost:8080'))
    List<ConsulNewServiceEntry> registrations = []
    int lookups = 0

    void 'an empty #status heartbeat result re-registers the service with a #expectedCheckStatus check'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.empty())

        when:
        autoRegistration.pulsate(instance, status)

        then:
        registrations.size() == 1
        registrations[0].checks()*.status == [expectedCheckStatus]
        lookups == 0

        where:
        status            | expectedCheckStatus
        HealthStatus.UP   | 'passing'
        HealthStatus.DOWN | 'critical'
    }

    void 'an acknowledged heartbeat does not re-register the service'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.just(HttpStatus.OK))

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        registrations.isEmpty()
        lookups == 0
    }

    void 'a #status heartbeat rejected for an unknown check (#description) re-registers the service with a #expectedCheckStatus check'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.error(error))

        when:
        autoRegistration.pulsate(instance, status)

        then:
        registrations.size() == 1
        registrations[0].checks()*.status == [expectedCheckStatus]
        lookups == 0

        where:
        description                     | status            | error
        '404'                           | HealthStatus.UP   | new HttpClientResponseException('Not Found', HttpResponse.notFound())
        '404'                           | HealthStatus.DOWN | new HttpClientResponseException('Not Found', HttpResponse.notFound())
        '500 unknown check body'        | HealthStatus.UP   | serverError('Unknown check "service:test-heartbeat:8080"')
        '500 unknown check body'        | HealthStatus.DOWN | serverError('Unknown check "service:test-heartbeat:8080"')
        '500 without TTL body'          | HealthStatus.UP   | serverError('CheckID "service:test-heartbeat:8080" does not have associated TTL')
        '500 unknown check message'     | HealthStatus.UP   | new HttpClientResponseException('Unknown check', HttpResponse.serverError())
        'wrapped 404'                   | HealthStatus.UP   | new RuntimeException('wrapped', new HttpClientResponseException('Not Found', HttpResponse.notFound()))
        expectedCheckStatus = status == HealthStatus.UP ? 'passing' : 'critical'
    }

    void 'a heartbeat failing with #description re-registers the service when Consul no longer knows it'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.error(error), Mono.just([:]))

        when:
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        lookups == 1
        registrations.size() == 1
        registrations[0].checks()*.status == ['critical']

        where:
        description             | error
        'an unrelated 500'      | serverError('rpc error making call: No cluster leader')
        'a 500 without a body'  | new HttpClientResponseException('Internal Server Error', HttpResponse.serverError())
        'a 503'                 | new HttpClientResponseException('Unavailable', HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE))
        'a 599 from a proxy'    | new HttpClientResponseException('Proxy Error', HttpResponse.serverError().status(599, 'Proxy Error'))
        'a generic error'       | new IOException('Connection refused')
    }

    void 'a failing heartbeat does not re-register the service when Consul still knows it'() {
        given:
        Map<String, ConsulServiceEntry> services = [(serviceId()): new ConsulServiceEntry(SERVICE_NAME, 'localhost', 8080, [], serviceId(), [:])]
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.error(new IOException('Connection refused')), Mono.just(services))

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        lookups == 1
        registrations.isEmpty()
    }

    void 'a failing registration lookup after a failing heartbeat is tolerated'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration(
                Mono.error(new IOException('Connection refused')),
                Mono.error(new IOException('Still refused')))

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        noExceptionThrown()
        lookups == 1
        registrations.isEmpty()
    }

    void 'a configured check ID is used by the heartbeat, the re-registration and the following heartbeat'() {
        given:
        ApplicationContext customContext = ApplicationContext.run([
                'micronaut.application.name'         : SERVICE_NAME,
                'consul.client.host'                 : 'localhost',
                'consul.client.port'                 : 8500,
                'consul.client.registration.check.id': 'my-ttl-check',
        ])
        List<String> reportedCheckIds = []
        List<Publisher<HttpStatus>> results = [Mono.empty(), Mono.just(HttpStatus.OK)]
        ConsulClient consulClient = Stub(ConsulClient) {
            pass(_ as String) >> { String checkId -> reportedCheckIds << checkId; results.remove(0) }
            register(_ as ConsulNewServiceEntry) >> { ConsulNewServiceEntry entry ->
                registrations << entry
                Mono.just(HttpStatus.OK)
            }
        }
        ConsulAutoRegistration autoRegistration = new ConsulAutoRegistration(
                customContext.environment,
                consulClient,
                customContext.getBean(HeartbeatConfiguration),
                customContext.getBean(ConsulConfiguration),
                customContext.getBean(ServiceInstanceIdGenerator))
        autoRegistration.@registered.set(true)

        when: 'Consul does not know the check, then the heartbeat after the re-registration is acknowledged'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        reportedCheckIds == ['my-ttl-check', 'my-ttl-check']
        registrations.size() == 1
        registrations[0].checks()*.id == ['my-ttl-check']

        cleanup:
        customContext.close()
    }

    void 'a re-registration runs an overridden register method'() {
        given:
        List<ServiceInstance> overridden = []
        ConsulClient consulClient = Stub(ConsulClient) {
            pass(*_) >> Mono.empty()
            register(_ as ConsulNewServiceEntry) >> { ConsulNewServiceEntry entry ->
                registrations << entry
                Mono.just(HttpStatus.OK)
            }
        }
        ConsulAutoRegistration autoRegistration = new ConsulAutoRegistration(
                context.environment,
                consulClient,
                context.getBean(HeartbeatConfiguration),
                context.getBean(ConsulConfiguration),
                context.getBean(ServiceInstanceIdGenerator)) {
            @Override
            protected void register(ServiceInstance serviceInstance) {
                overridden << serviceInstance
                super.register(serviceInstance)
            }
        }
        autoRegistration.@registered.set(true)

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        overridden == [instance]
        registrations.size() == 1
        registrations[0].checks()*.status == ['passing']
    }

    void 'a heartbeat answered after the de-registration does not register the instance again'() {
        given:
        Sinks.One<HttpStatus> heartbeat = Sinks.one()
        ConsulAutoRegistration autoRegistration = autoRegistration(heartbeat.asMono())

        when: 'a heartbeat is sent, then the instance de-registers before Consul answers'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.deregister(instance)

        and: 'Consul answers that it does not know the check'
        heartbeat.tryEmitEmpty()

        then:
        registrations.isEmpty()

        when: 'the instance registers again, for example after a restart'
        autoRegistration.register(instance)

        then:
        registrations.size() == 1
    }

    void 'a de-registration waits for a re-registration Consul has not answered yet'() {
        given: 'a heartbeat Consul does not acknowledge, and a re-registration Consul answers late'
        List<String> events = new CopyOnWriteArrayList<>()
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.empty(), Mono.error(new IllegalStateException('unexpected lookup')),
                Mono.delay(Duration.ofMillis(300)).thenReturn(HttpStatus.OK).doOnSuccess { events << 'registered' },
                events)

        when: 'the instance de-registers while the re-registration is in flight'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.deregister(instance)

        then: 'the de-registration is sent once Consul answered the re-registration, so it is not undone by it'
        new PollingConditions(timeout: 5).eventually {
            assert events == ['registered', 'deregister']
        }
        registrations.size() == 1
    }

    void 'a de-registration waits for overlapping re-registrations that Consul answers in reverse order'() {
        given: 'heartbeats Consul does not acknowledge, and re-registrations Consul answers when the test says so'
        List<String> events = new CopyOnWriteArrayList<>()
        Sinks.One<HttpStatus> first = Sinks.one()
        Sinks.One<HttpStatus> second = Sinks.one()
        ConsulAutoRegistration autoRegistration = autoRegistration(Mono.empty(), Mono.error(new IllegalStateException('unexpected lookup')),
                [first.asMono().doOnSuccess { events << 'registered first' },
                 second.asMono().doOnSuccess { events << 'registered second' }],
                events)

        when: 'the instance de-registers while both re-registrations are in flight'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.UP)
        // a fail-fast de-registration blocks until it was sent
        Thread deregistering = daemon { autoRegistration.deregister(instance) }
        awaitBlockedOrDone(deregistering)

        and: 'Consul answers the second re-registration'
        second.tryEmitValue(HttpStatus.OK)

        then: 'the de-registration still waits for the first'
        !events.contains('deregister')

        when: 'Consul answers the first re-registration'
        first.tryEmitValue(HttpStatus.OK)

        then: 'the de-registration is sent once, after both, so neither undoes it'
        new PollingConditions(timeout: 5).eventually {
            assert events.count('deregister') == 1
            assert events.last() == 'deregister'
            assert events.toSet() == ['registered first', 'registered second', 'deregister'] as Set
            assert !deregistering.alive
        }
        registrations.size() == 2
    }

    void 'a fail-fast shutdown during a re-registration waits for another re-registration in flight'() {
        given: 'a first re-registration Consul answers when the test says so, and a second one that fails'
        assert context.getBean(ConsulConfiguration).registration.failFast
        List<String> events = new CopyOnWriteArrayList<>()
        Sinks.One<HttpStatus> first = Sinks.one()
        ConsulAutoRegistration registration
        ServiceInstance server = embeddedServerInstance { registration.deregister(it) }
        registration = autoRegistration(Mono.empty(), Mono.error(new IllegalStateException('unexpected lookup')),
                [first.asMono().doOnSuccess { events << 'registered first' },
                 Mono.error(serverError('unavailable'))],
                events)

        when: 'the first re-registration is in flight'
        registration.pulsate(server, HealthStatus.UP)

        and: 'the second fails, so the server stops and de-registers while the first is in flight'
        Thread stopping = daemon { registration.pulsate(server, HealthStatus.UP) }
        awaitBlockedOrDone(stopping)

        and: 'Consul answers the first re-registration'
        Thread answering = daemon { first.tryEmitValue(HttpStatus.OK) }

        then: 'the shutdown does not hang, and de-registers once the first re-registration was answered'
        new PollingConditions(timeout: 5).eventually {
            assert events == ['registered first', 'deregister']
            assert !stopping.alive
            assert !answering.alive
        }
    }

    private ConsulAutoRegistration autoRegistration(Publisher<HttpStatus> heartbeatResult,
                                                    Publisher<Map<String, ConsulServiceEntry>> services = Mono.error(new IllegalStateException('unexpected lookup')),
                                                    Object registerResult = Mono.just(HttpStatus.OK),
                                                    List<String> events = []) {
        ConsulClient consulClient = Stub(ConsulClient) {
            pass(*_) >> heartbeatResult
            fail(*_) >> heartbeatResult
            findServices() >> { lookups++; services }
            deregister(_ as String) >> Mono.fromCallable { events << 'deregister'; HttpStatus.OK }
            register(_ as ConsulNewServiceEntry) >> { ConsulNewServiceEntry entry ->
                registrations << entry
                registerResult instanceof List ? registerResult.remove(0) : registerResult
            }
        }
        ConsulAutoRegistration autoRegistration = new ConsulAutoRegistration(
                context.environment,
                consulClient,
                context.getBean(HeartbeatConfiguration),
                context.getBean(ConsulConfiguration),
                context.getBean(ServiceInstanceIdGenerator))
        autoRegistration.@registered.set(true)
        autoRegistration
    }

    private String serviceId() {
        context.getBean(ServiceInstanceIdGenerator).generateId(context.environment, instance)
    }

    private static HttpClientResponseException serverError(String body) {
        new HttpClientResponseException('Internal Server Error', HttpResponse.serverError().body(body))
    }

    private ServiceInstance embeddedServerInstance(Closure<?> onStop) {
        EmbeddedServerInstance serverInstance
        EmbeddedServer server = Stub(EmbeddedServer) {
            getApplicationConfiguration() >> context.getBean(ApplicationConfiguration)
            stop() >> { onStop.call(serverInstance); null }
        }
        serverInstance = Stub(EmbeddedServerInstance) {
            getId() >> SERVICE_NAME
            getURI() >> new URI('http://localhost:8080')
            getHost() >> 'localhost'
            getPort() >> 8080
            getMetadata() >> ConvertibleValues.EMPTY
            getEmbeddedServer() >> server
        }
        serverInstance
    }

    private static Thread daemon(Closure<?> body) {
        Thread thread = new Thread(body)
        thread.daemon = true
        thread.start()
        thread
    }

    // waits until the thread is parked, as by a blocking de-registration, or finished
    private static void awaitBlockedOrDone(Thread thread) {
        new PollingConditions(timeout: 5).eventually {
            assert thread.state == Thread.State.WAITING || !thread.alive
        }
    }
}
