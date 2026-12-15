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
import io.micronaut.discovery.EmbeddedServerInstance
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.ServiceInstanceIdGenerator
import io.micronaut.discovery.consul.ConsulConfiguration
import io.micronaut.discovery.consul.client.v1.ConsulCheck
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.discovery.consul.client.v1.ConsulNewServiceEntry
import io.micronaut.health.HeartbeatConfiguration
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.server.EmbeddedServer
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.test.scheduler.VirtualTimeScheduler
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Timeout
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies how {@link ConsulAutoRegistration} deregisters the checks a re-registration drops, without a Consul server.
 */
class ConsulAutoRegistrationDroppedChecksSpec extends Specification {

    private static final String SERVICE_NAME = 'test-dropped-checks'

    @Shared
    @AutoCleanup
    ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name': SERVICE_NAME,
            'consul.client.host'        : 'localhost',
            'consul.client.port'        : 8500,
    ])

    ServiceInstance instance = ServiceInstance.of(SERVICE_NAME, new URL('http://localhost:8080'))
    PollingConditions conditions = new PollingConditions(timeout: 5)

    // the IDs of the checks added by the customizer to the next registrations
    List<String> extraChecks = []
    // the answers to the next registrations, the last one is reused
    List<Publisher<HttpStatus>> registerResults = []
    // the answers to the next check deregistrations, the last one is reused
    List<Publisher<HttpStatus>> deregisterResults = []
    // the requests sent to Consul, in their order
    List<String> events = new CopyOnWriteArrayList<>()

    void 'a check dropped by a registration that failed is deregistered after the next registration'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration()
        extraChecks = ['extra']
        registerResults = [Mono.just(HttpStatus.OK), Mono.error(serverError()), Mono.just(HttpStatus.OK)]

        when: 'the check is dropped by a registration Consul fails, then by one it acknowledges'
        autoRegistration.register(instance)
        extraChecks = []
        autoRegistration.register(instance)
        autoRegistration.register(instance)

        then:
        conditions.eventually {
            assert events == ["register [${defaultCheck()}, extra]".toString(),
                              "register [${defaultCheck()}]".toString(),
                              "register [${defaultCheck()}]".toString(),
                              'deregister extra']
        }
    }

    void 'a dropped check whose deregistration failed is deregistered again with the next registration'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration()
        extraChecks = ['extra']
        deregisterResults = [Mono.error(serverError()), Mono.just(HttpStatus.OK)]

        when:
        autoRegistration.register(instance)
        extraChecks = []
        autoRegistration.register(instance)
        autoRegistration.register(instance)
        autoRegistration.register(instance)

        then: 'it is deregistered again until Consul acknowledges it, and then no more'
        conditions.eventually {
            assert events.count { it == 'deregister extra' } == 2
            assert events.count { it.startsWith('register') } == 4
        }
        events.findIndexOf { it == 'deregister extra' } < events.findLastIndexOf { it == 'deregister extra' }
        events.last() == "register [${defaultCheck()}]".toString()
    }

    void 'a check defined again by a registration sent while the previous one is pending is not deregistered after it'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration()
        Sinks.One<HttpStatus> delayed = Sinks.one()
        extraChecks = ['extra']
        registerResults = [Mono.just(HttpStatus.OK), delayed.asMono(), Mono.just(HttpStatus.OK)]

        when: 'a registration drops the check, and the next one defines it again before Consul answers the first'
        autoRegistration.register(instance)
        extraChecks = []
        autoRegistration.register(instance)
        extraChecks = ['extra']
        autoRegistration.register(instance)
        delayed.tryEmitValue(HttpStatus.OK)

        then: 'the check is registered last'
        conditions.eventually {
            assert events.count { it.startsWith('register') } == 3
            assert events.last() == "register [${defaultCheck()}, extra]".toString()
        }
    }

    void 'a check a customizer adds without an ID is deregistered once it is dropped (id: #customId)'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration { List<ConsulCheck> checks ->
            if (extraChecks) {
                ConsulCheck check = new ConsulCheck()
                check.id = customId
                check.name = 'custom'
                check.ttl = '30s'
                checks << check
            }
        }
        extraChecks = ['custom']

        when:
        autoRegistration.register(instance)
        extraChecks = []
        autoRegistration.register(instance)

        then: 'the check gets an ID derived from its name'
        conditions.eventually {
            assert events == ["register [${defaultCheck()}, service:${serviceId()}:custom]".toString(),
                              "register [${defaultCheck()}]".toString(),
                              "deregister service:${serviceId()}:custom".toString()]
        }

        where:
        customId << [null, '']
    }

    void 'a dropped check whose deregistration fails with a nonstandard status stays to deregister and the next one is deregistered'() {
        given:
        ConsulAutoRegistration autoRegistration = autoRegistration()
        extraChecks = ['first', 'second']
        deregisterResults = [Mono.error(nonstandardError()), Mono.just(HttpStatus.OK)]

        when:
        autoRegistration.register(instance)
        extraChecks = []
        autoRegistration.register(instance)
        autoRegistration.register(instance)

        then: 'only the check whose deregistration failed is deregistered again'
        conditions.eventually {
            assert events == ["register [${defaultCheck()}, first, second]".toString(),
                              "register [${defaultCheck()}]".toString(),
                              'deregister first',
                              'deregister second',
                              "register [${defaultCheck()}]".toString(),
                              'deregister first']
        }
    }

    void 'a failed fail-fast registration stops the server while another registration is queued'() {
        given:
        Sinks.One<HttpStatus> first = Sinks.one()
        registerResults = [first.asMono(), Mono.just(HttpStatus.OK)]
        ConsulAutoRegistration autoRegistration = autoRegistration()
        Thread stopping = null
        EmbeddedServer server = Stub(EmbeddedServer) {
            stop() >> {
                stopping = Thread.currentThread()
                autoRegistration.deregister(instance)
                events << 'stopped'
                return delegate
            }
        }
        ServiceInstance embedded = new EmbeddedServerInstance() {
            @Override
            String getId() { instance.id }

            @Override
            URI getURI() { instance.URI }

            @Override
            EmbeddedServer getEmbeddedServer() { server }
        }

        when: 'the first registration fails once the second is queued behind it'
        autoRegistration.register(embedded)
        autoRegistration.register(embedded)
        Thread failing = new Thread({ first.tryEmitError(serverError()) })
        failing.daemon = true
        failing.start()
        failing.join(5000)

        then: 'the queued registration runs, then the service is de-registered and the server stopped'
        !failing.alive
        events == ["register [${defaultCheck()}]".toString(),
                   "register [${defaultCheck()}]".toString(),
                   "deregister service ${serviceId()}".toString(),
                   'stopped']
        stopping == failing
    }

    // advancing the virtual time runs the timeout on this thread, so a registration that blocked it would hang the test
    @Timeout(30)
    void 'a fail-fast registration that times out releases itself before the queued registration starts'() {
        given: 'registrations that time out'
        ApplicationContext timingOut = ApplicationContext.run([
                'micronaut.application.name'        : SERVICE_NAME,
                'consul.client.host'                : 'localhost',
                'consul.client.port'                : 8500,
                'consul.client.registration.timeout': '200ms',
        ])
        // the registration timeouts run on virtual time, so that the second registration is queued between them
        VirtualTimeScheduler virtualTime = VirtualTimeScheduler.getOrSet()
        ConsulAutoRegistration autoRegistration = autoRegistration(null, timingOut)
        // the first registration is never answered, the second fails at once
        registerResults = [Mono.never(), Mono.error(serverError())]
        EmbeddedServer server = Stub(EmbeddedServer) {
            stop() >> {
                autoRegistration.deregister(instance)
                events << 'stopped'
                return delegate
            }
        }
        ServiceInstance embedded = new EmbeddedServerInstance() {
            @Override
            String getId() { instance.id }

            @Override
            URI getURI() { instance.URI }

            @Override
            EmbeddedServer getEmbeddedServer() { server }
        }

        when: 'the first registration times out while the second is queued behind it'
        autoRegistration.register(embedded)
        // queued later, so that the registration timeout, which includes the time spent queued, ends after the first
        // one released it
        virtualTime.advanceTimeBy(Duration.ofMillis(100))
        autoRegistration.register(embedded)
        // the first registration times out
        virtualTime.advanceTimeBy(Duration.ofMillis(100))

        then: 'the queued registration reaches Consul, then the server is stopped once Consul received the de-registration of the service'
        conditions.eventually {
            int deregistration = events.indexOf("deregister service ${serviceId()}".toString())
            assert deregistration >= 0
            assert deregistration < events.indexOf('stopped')
            assert events.subList(0, deregistration).count { it.startsWith('register ') } == 2
        }

        cleanup:
        timingOut.close()
        VirtualTimeScheduler.reset()
    }

    private ConsulAutoRegistration autoRegistration(Closure customize = null, ApplicationContext context = this.context) {
        ConsulClient consulClient = Stub(ConsulClient) {
            register(_ as ConsulNewServiceEntry) >> { ConsulNewServiceEntry entry ->
                Mono.defer {
                    events << "register ${entry.checks()*.id}".toString()
                    next(registerResults)
                }
            }
            deregister(_ as String) >> { String serviceId ->
                Mono.defer {
                    events << "deregister service ${serviceId}".toString()
                    Mono.just(HttpStatus.OK)
                }
            }
        }
        ConsulCheckCustomizer customizer = { ServiceInstance instance, String serviceId, List<ConsulCheck> checks ->
            if (customize != null) {
                customize(checks)
            } else {
                extraChecks.each { String id ->
                    ConsulCheck check = new ConsulCheck()
                    check.id = id
                    check.name = id
                    check.ttl = '30s'
                    checks << check
                }
            }
        } as ConsulCheckCustomizer
        ConsulAutoRegistration autoRegistration = new ConsulAutoRegistration(
                context.environment,
                consulClient,
                context.getBean(HeartbeatConfiguration),
                context.getBean(ConsulConfiguration),
                context.getBean(ServiceInstanceIdGenerator),
                List.of(),
                List.of(customizer))
        autoRegistration.checkDeregistrationClient = { String checkId ->
            Mono.defer {
                events << "deregister ${checkId}".toString()
                next(deregisterResults)
            }
        } as ConsulCheckDeregistrationClient
        autoRegistration
    }

    private static Publisher<HttpStatus> next(List<Publisher<HttpStatus>> results) {
        if (results.isEmpty()) {
            return Mono.just(HttpStatus.OK)
        }
        results.size() > 1 ? results.remove(0) : results[0]
    }

    private String defaultCheck() {
        "service:${serviceId()}"
    }

    private String serviceId() {
        context.getBean(ServiceInstanceIdGenerator).generateId(context.environment, instance)
    }

    private static HttpClientResponseException nonstandardError() {
        new HttpClientResponseException('Proxy Error', HttpResponse.serverError().status(599, 'Proxy Error'))
    }

    private static HttpClientResponseException serverError() {
        new HttpClientResponseException('Internal Server Error', HttpResponse.serverError())
    }
}
