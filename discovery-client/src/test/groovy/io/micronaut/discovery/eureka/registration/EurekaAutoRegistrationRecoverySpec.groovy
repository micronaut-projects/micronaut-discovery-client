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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.micronaut.context.env.Environment
import io.micronaut.core.convert.value.ConvertibleValues
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.ServiceInstanceIdGenerator
import io.micronaut.discovery.eureka.EurekaConfiguration
import io.micronaut.discovery.eureka.client.v2.EurekaClient
import io.micronaut.discovery.eureka.client.v2.InstanceInfo
import io.micronaut.discovery.registration.AutoRegistration
import io.micronaut.health.HealthStatus
import io.micronaut.health.HeartbeatConfiguration
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.exceptions.HttpClientException
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.ApplicationConfiguration
import io.micronaut.runtime.server.EmbeddedServer
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.test.scheduler.VirtualTimeScheduler
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies how {@link EurekaAutoRegistration} recovers when Eureka does not acknowledge a heartbeat
 * or a status update, as the Micronaut Reactor HTTP client reports a 404 response with an empty result.
 */
class EurekaAutoRegistrationRecoverySpec extends Specification {

    EurekaClient eurekaClient = Mock()

    EurekaConfiguration.EurekaRegistrationConfiguration registrationConfiguration = new EurekaConfiguration.EurekaRegistrationConfiguration(
            Stub(EmbeddedServer) {
                getHost() >> 'localhost'
                getPort() >> 8080
            },
            new ApplicationConfiguration(),
            null,
            'test-app',
            'localhost',
            8080,
            '127.0.0.1',
            'test-instance',
            null
    )

    EurekaAutoRegistration autoRegistration = new EurekaAutoRegistration(
            Stub(Environment),
            eurekaClient,
            new EurekaConfiguration(new EurekaConfiguration.EurekaConnectionPoolConfiguration(), new ApplicationConfiguration(), registrationConfiguration),
            new HeartbeatConfiguration(),
            Stub(ServiceInstanceIdGenerator)
    )

    ServiceInstance instance = Stub(ServiceInstance) {
        getId() >> 'test-app'
        getMetadata() >> ConvertibleValues.empty()
    }

    List<ILoggingEvent> events = new CopyOnWriteArrayList<>()

    AppenderBase<ILoggingEvent> appender = new AppenderBase<ILoggingEvent>() {
        @Override
        protected void append(ILoggingEvent event) {
            events << event
        }
    }

    Logger logger = (Logger) LoggerFactory.getLogger(AutoRegistration)

    void setup() {
        appender.start()
        logger.addAppender(appender)
        autoRegistration.@registered.set(true)
    }

    void cleanup() {
        logger.detachAppender(appender)
        VirtualTimeScheduler.reset()
    }

    void 'a heartbeat Eureka does not acknowledge re-registers the instance as UP'() {
        given:
        registrationConfiguration.instanceInfo.status = InstanceInfo.Status.STARTING

        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        1 * eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.empty()
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.UP }) >> Mono.just(HttpStatus.NO_CONTENT)
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >> Mono.just(HttpStatus.OK)
        events.any { it.level == Level.WARN && it.formattedMessage.contains('did not acknowledge the heartbeat') }
        autoRegistration.@registered.get()
        registrationConfiguration.instanceInfo.status == InstanceInfo.Status.STARTING
    }

    void 'a status update Eureka does not acknowledge re-registers the instance with the reported status'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        0 * eurekaClient.heartbeat(*_)
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.empty()
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.DOWN }) >> Mono.just(HttpStatus.NO_CONTENT)
        events.any { it.level == Level.WARN && it.formattedMessage.contains('did not acknowledge the status DOWN') }

        and: 'the status is reported again with the next heartbeat'
        autoRegistration.@currentReport.get() == null
    }

    void 'a status update failing with a server error does not re-register the instance'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.error(new HttpClientResponseException('Internal Server Error', HttpResponse.serverError()))
        0 * eurekaClient.register(*_)
        events.any { it.level == Level.ERROR && it.formattedMessage.startsWith('Error reporting state to Eureka: ') }
        autoRegistration.@currentReport.get().status() == HealthStatus.DOWN
    }

    void 'a heartbeat failing with a server error does not re-register the instance'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        1 * eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.error(new HttpClientResponseException('Internal Server Error', HttpResponse.serverError()))
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >> Mono.just(HttpStatus.OK)
        0 * eurekaClient.register(*_)
        events.any { it.level == Level.ERROR && it.formattedMessage.startsWith('Error reporting passing state to Eureka: ') }
    }

    void 'a re-registration does not change the configured status'() {
        given:
        registrationConfiguration.instanceInfo.status = InstanceInfo.Status.STARTING

        when: 'Eureka lost the instance while it reported DOWN'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.empty()
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.DOWN }) >> Mono.just(HttpStatus.NO_CONTENT)
        registrationConfiguration.instanceInfo.status == InstanceInfo.Status.STARTING

        when: 'the instance is registered again, as on startup'
        autoRegistration.register(instance)

        then: 'it is registered with the configured status'
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.STARTING }) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a heartbeat and a status update of the same report re-register only once'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        1 * eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.empty()
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >> Mono.empty()
        1 * eurekaClient.register('test-app', _) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a late status update superseded by a newer status does not re-register the instance'() {
        given:
        Sinks.One<HttpStatus> downReport = Sinks.one()
        eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> downReport.asMono()
        eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >> Mono.just(HttpStatus.OK)
        eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.just(HttpStatus.OK)

        when: 'DOWN is reported, then UP before Eureka answers the DOWN report'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)
        autoRegistration.pulsate(instance, HealthStatus.UP)

        and: 'Eureka answers the DOWN report with a 404'
        downReport.tryEmitError(new HttpClientResponseException('Not Found', HttpResponse.notFound()))

        then: 'the instance is not registered with the stale DOWN status'
        0 * eurekaClient.register(*_)
        autoRegistration.@currentReport.get().status() == HealthStatus.UP
    }

    void 'a late heartbeat superseded by a DOWN report does not re-register the instance as UP'() {
        given:
        Sinks.One<HttpStatus> heartbeat = Sinks.one()
        eurekaClient.heartbeat('test-app', 'test-instance') >> heartbeat.asMono()
        eurekaClient.updateStatus(*_) >> Mono.just(HttpStatus.OK)

        when: 'UP is reported, then DOWN before Eureka answers the heartbeat'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        and: 'Eureka does not acknowledge the heartbeat'
        heartbeat.tryEmitEmpty()

        then: 'the instance is not registered as UP'
        0 * eurekaClient.register(*_)
        autoRegistration.@currentReport.get().status() == HealthStatus.DOWN
    }

    void 'a late status update followed by an equal DOWN status still re-registers the instance'() {
        given:
        Sinks.One<HttpStatus> downReport = Sinks.one()
        HealthStatus describedDown = HealthStatus.DOWN.describe('still down')
        assert describedDown == HealthStatus.DOWN && !describedDown.is(HealthStatus.DOWN)

        when: 'DOWN is reported, then an equal DOWN status before Eureka answers the first report'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)
        autoRegistration.pulsate(instance, describedDown)

        and: 'Eureka answers the first report with a 404'
        downReport.tryEmitError(new HttpClientResponseException('Not Found', HttpResponse.notFound()))

        then: 'only the first DOWN status is sent and the instance is re-registered as DOWN'
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> downReport.asMono()
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.DOWN }) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a late status update of a report whose recovery is done does not register the instance again'() {
        given:
        Sinks.One<HttpStatus> firstUpdate = Sinks.one()
        eurekaClient.heartbeat('test-app', 'test-instance') >>> [Mono.empty(), Mono.just(HttpStatus.OK)]
        eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >>> [firstUpdate.asMono(), Mono.just(HttpStatus.OK)]

        when: 'Eureka does not acknowledge the first UP heartbeat, then acknowledges the second UP pulse'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.UP)

        and: 'Eureka answers the status update of the first pulse with a 404'
        firstUpdate.tryEmitError(new HttpClientResponseException('Not Found', HttpResponse.notFound()))

        then: 'the instance is registered once, by the recovery of the first pulse'
        1 * eurekaClient.register('test-app', _) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a report a recovery claims while an equal pulse selects it is not claimed again'() {
        given: 'a status whose comparison, once armed, runs a recovery of the pending report: as a 404 answered between the read and the publication of the report by an equal pulse'
        boolean armed = false
        boolean claimed = false
        HealthStatus up = new HealthStatus('UP') {
            @Override
            boolean equals(Object other) {
                if (armed && !claimed) {
                    claimed = true
                    autoRegistration.reRegister(instance, autoRegistration.@currentReport.get())
                }
                // by name: the equality of HealthStatus also compares the classes
                other instanceof HealthStatus && ((HealthStatus) other).name.equals(name)
            }
        }

        and: 'a first UP pulse whose status update Eureka has not answered yet'
        Sinks.One<HttpStatus> firstUpdate = Sinks.one()
        eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.just(HttpStatus.OK)
        eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >>> [firstUpdate.asMono(), Mono.just(HttpStatus.OK)]
        autoRegistration.pulsate(instance, up)
        armed = true

        when: 'an equal UP pulse runs, then Eureka answers the first status update with a 404'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        firstUpdate.tryEmitError(new HttpClientResponseException('Not Found', HttpResponse.notFound()))

        then: 'the instance is registered once, by the recovery that claimed the report'
        claimed
        1 * eurekaClient.register('test-app', _) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a re-registration copies metadata containing a null value'() {
        given:
        Map<String, String> metadata = new HashMap<>()
        metadata.put('zone', 'z1')
        metadata.put('empty', null)
        registrationConfiguration.instanceInfo.setMetadata(metadata)

        when:
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.empty()
        1 * eurekaClient.register('test-app', { InstanceInfo info ->
            info.status == InstanceInfo.Status.DOWN && info.metadata.zone == 'z1' && info.metadata.containsKey('empty')
        }) >> Mono.just(HttpStatus.NO_CONTENT)
    }

    void 'a re-registration runs an overridden register method'() {
        given:
        List<ServiceInstance> registrations = []
        EurekaAutoRegistration overriding = new EurekaAutoRegistration(
                Stub(Environment),
                eurekaClient,
                new EurekaConfiguration(new EurekaConfiguration.EurekaConnectionPoolConfiguration(), new ApplicationConfiguration(), registrationConfiguration),
                new HeartbeatConfiguration(),
                Stub(ServiceInstanceIdGenerator)
        ) {
            @Override
            protected void register(ServiceInstance serviceInstance) {
                registrations << serviceInstance
                super.register(serviceInstance)
            }
        }
        overriding.@registered.set(true)

        when:
        overriding.pulsate(instance, HealthStatus.DOWN)

        then:
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.empty()
        1 * eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.DOWN }) >> Mono.just(HttpStatus.NO_CONTENT)
        registrations == [instance]
    }

    void 'overlapping re-registrations reach Eureka in the order they were made'() {
        given:
        Sinks.One<HttpStatus> downRegistration = Sinks.one()
        Sinks.One<HttpStatus> upRegistration = Sinks.one()
        List<InstanceInfo.Status> sent = new CopyOnWriteArrayList<>()
        eurekaClient.heartbeat(*_) >> Mono.empty()
        eurekaClient.updateStatus(*_) >> Mono.empty()
        eurekaClient.register('test-app', _) >> { String app, InstanceInfo info ->
            sent << info.status
            info.status == InstanceInfo.Status.DOWN ? downRegistration.asMono() : upRegistration.asMono()
        }

        when: 'Eureka lost the instance while it reported DOWN'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then: 'the DOWN re-registration is in flight'
        sent == [InstanceInfo.Status.DOWN]

        when: 'the instance reports UP, which Eureka does not acknowledge either'
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then: 'the UP re-registration waits for the DOWN one'
        sent == [InstanceInfo.Status.DOWN]

        when: 'Eureka completes the DOWN re-registration'
        downRegistration.tryEmitValue(HttpStatus.NO_CONTENT)

        then: 'the UP re-registration reaches Eureka last'
        sent == [InstanceInfo.Status.DOWN, InstanceInfo.Status.UP]

        when:
        upRegistration.tryEmitValue(HttpStatus.NO_CONTENT)

        then:
        autoRegistration.@pendingRegistrations.isEmpty()
    }

    void 'a re-registration is sent once the re-registration in flight before it failed'() {
        given:
        Sinks.One<HttpStatus> downRegistration = Sinks.one()
        List<InstanceInfo.Status> sent = new CopyOnWriteArrayList<>()
        eurekaClient.heartbeat(*_) >> Mono.empty()
        eurekaClient.updateStatus(*_) >> Mono.empty()
        eurekaClient.register('test-app', _) >> { String app, InstanceInfo info ->
            sent << info.status
            info.status == InstanceInfo.Status.DOWN ? downRegistration.asMono() : Mono.just(HttpStatus.NO_CONTENT)
        }

        when: 'a DOWN re-registration is in flight when an UP one is made'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)
        autoRegistration.pulsate(instance, HealthStatus.UP)

        and: 'the DOWN re-registration fails'
        downRegistration.tryEmitError(new HttpClientResponseException('Internal Server Error', HttpResponse.serverError()))

        then: 'the UP re-registration is still sent'
        sent == [InstanceInfo.Status.DOWN, InstanceInfo.Status.UP]
        autoRegistration.@pendingRegistrations.isEmpty()
    }

    void 'a queued re-registration sends the status reported after it was made'() {
        given: 'Eureka acknowledges neither heartbeats nor status updates, until it accepts a DOWN status update'
        Sinks.One<HttpStatus> downRegistration = Sinks.one()
        List<InstanceInfo.Status> sent = new CopyOnWriteArrayList<>()
        List<Mono<HttpStatus>> statusUpdates = [Mono.empty(), Mono.empty(), Mono.just(HttpStatus.OK)]
        eurekaClient.heartbeat(*_) >> Mono.empty()
        eurekaClient.updateStatus(*_) >> { statusUpdates.remove(0) }
        eurekaClient.register('test-app', _) >> { String app, InstanceInfo info ->
            sent << info.status
            sent.size() == 1 ? downRegistration.asMono() : Mono.just(HttpStatus.NO_CONTENT)
        }

        when: 'a DOWN re-registration is in flight when an UP one is queued'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)
        autoRegistration.pulsate(instance, HealthStatus.UP)

        and: 'Eureka accepts a newer DOWN status before the UP re-registration is sent'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)
        downRegistration.tryEmitValue(HttpStatus.NO_CONTENT)

        then: 'the queued re-registration sends DOWN, so it does not undo the newer status'
        sent == [InstanceInfo.Status.DOWN, InstanceInfo.Status.DOWN]
    }

    void 'a status reported while a re-registration is in flight is reported again with the next heartbeat'() {
        given: 'Eureka does not acknowledge an UP heartbeat, and answers the re-registration when the test says so'
        Sinks.One<HttpStatus> upRegistration = Sinks.one()
        List<Mono<HttpStatus>> statusUpdates = [Mono.empty(), Mono.just(HttpStatus.OK), Mono.just(HttpStatus.OK)]
        List<InstanceInfo.Status> reported = new CopyOnWriteArrayList<>()
        eurekaClient.heartbeat(*_) >> Mono.empty()
        eurekaClient.updateStatus('test-app', 'test-instance', _) >> { String app, String id, InstanceInfo.Status status ->
            reported << status
            statusUpdates.remove(0)
        }
        eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.UP }) >> upRegistration.asMono()

        when: 'an UP re-registration is in flight when Eureka accepts a DOWN status'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        and: 'Eureka then records the UP re-registration'
        upRegistration.tryEmitValue(HttpStatus.NO_CONTENT)

        and: 'the next heartbeat reports an equal DOWN status'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then: 'DOWN is reported again, as the re-registration may have undone it'
        reported == [InstanceInfo.Status.UP, InstanceInfo.Status.DOWN, InstanceInfo.Status.DOWN]
    }

    void 'a heartbeat failing with a nonstandard status code is logged and does not re-register the instance'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.UP)

        then:
        1 * eurekaClient.heartbeat('test-app', 'test-instance') >> Mono.error(new HttpClientResponseException('Network Connect Timeout', HttpResponse.status(599, 'Network Connect Timeout')))
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.UP) >> Mono.just(HttpStatus.OK)
        0 * eurekaClient.register(*_)
        events.any { it.level == Level.ERROR && it.formattedMessage == 'Error reporting passing state to Eureka: Network Connect Timeout' }
    }

    void 'a status update failing with a nonstandard status code is logged and does not re-register the instance'() {
        when:
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then:
        1 * eurekaClient.updateStatus('test-app', 'test-instance', InstanceInfo.Status.DOWN) >> Mono.error(new HttpClientResponseException('Network Connect Timeout', HttpResponse.status(599, 'Network Connect Timeout')))
        0 * eurekaClient.register(*_)
        events.any { it.level == Level.ERROR && it.formattedMessage == 'Error reporting state to Eureka: Network Connect Timeout' }
    }

    @Unroll
    void 'a status reported while a re-registration whose response is lost was in flight is reported again (#outcome)'() {
        given: 'fail-fast is disabled, so a lost registration response does not stop the server'
        registrationConfiguration.failFast = false

        and: 'the registration timeout, if any, runs on virtual time, so only the test decides when it fires'
        registrationConfiguration.timeout = timeout
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.getOrSet()
        Sinks.One<HttpStatus> upRegistration = Sinks.one()
        List<Mono<HttpStatus>> statusUpdates = [Mono.empty(), Mono.just(HttpStatus.OK), Mono.just(HttpStatus.OK)]
        // released once the outcome reached the registration publisher, after every hook between them ran
        CountDownLatch settled = new CountDownLatch(1)
        List<InstanceInfo.Status> reported = new CopyOnWriteArrayList<>()
        eurekaClient.heartbeat(*_) >> Mono.empty()
        eurekaClient.updateStatus('test-app', 'test-instance', _) >> { String app, String id, InstanceInfo.Status status ->
            reported << status
            statusUpdates.remove(0)
        }
        eurekaClient.register('test-app', { InstanceInfo info -> info.status == InstanceInfo.Status.UP }) >> upRegistration.asMono().doFinally { settled.countDown() }

        when: 'an UP re-registration is in flight when Eureka accepts a DOWN status'
        autoRegistration.pulsate(instance, HealthStatus.UP)
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        and: 'the response to the UP re-registration, which Eureka may have applied, is lost'
        loseResponse(upRegistration, scheduler)

        then: 'the failure or the cancellation reached the registration'
        settled.await(5, TimeUnit.SECONDS)

        when: 'the next heartbeat reports an equal DOWN status'
        autoRegistration.pulsate(instance, HealthStatus.DOWN)

        then: 'DOWN is reported again, as the re-registration may have undone it'
        reported == [InstanceInfo.Status.UP, InstanceInfo.Status.DOWN, InstanceInfo.Status.DOWN]

        where:
        outcome                      | timeout                | loseResponse
        // no timeout, so only the error can end the registration
        'the response fails'         | null                   | { Sinks.One<HttpStatus> registration, VirtualTimeScheduler virtualTime -> registration.tryEmitError(new HttpClientException('Connection reset')) }
        // never answered: the timeout fires only once virtual time passes it, after the DOWN status was reported
        'the registration times out' | Duration.ofMillis(200) | { Sinks.One<HttpStatus> registration, VirtualTimeScheduler virtualTime -> virtualTime.advanceTimeBy(Duration.ofMillis(200)) }
    }
}
