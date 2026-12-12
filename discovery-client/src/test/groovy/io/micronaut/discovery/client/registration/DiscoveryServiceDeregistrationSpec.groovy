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
package io.micronaut.discovery.client.registration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.registration.AutoRegistration
import io.micronaut.discovery.registration.RegistrationConfiguration
import io.micronaut.health.HealthStatus
import io.micronaut.http.HttpStatus
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Verifies the blocking and the non-blocking de-registration of {@link DiscoveryServiceAutoRegistration}.
 */
class DiscoveryServiceDeregistrationSpec extends Specification {

    RegistrationConfiguration registrationConfiguration = new RegistrationConfiguration() {}

    TestAutoRegistration autoRegistration = new TestAutoRegistration(registrationConfiguration)

    List<ILoggingEvent> events = new CopyOnWriteArrayList<>()

    AppenderBase<ILoggingEvent> appender = new AppenderBase<ILoggingEvent>() {
        @Override
        protected void append(ILoggingEvent event) {
            events << event
        }
    }

    Logger logger = (Logger) LoggerFactory.getLogger(AutoRegistration)

    ExecutorService executor = Executors.newSingleThreadExecutor()

    void setup() {
        appender.start()
        logger.addAppender(appender)
        autoRegistration.@registered.set(true)
    }

    void cleanup() {
        logger.detachAppender(appender)
        executor.shutdownNow()
    }

    @Unroll
    void 'a successful de-registration is logged and resets the registration (block: #block)'() {
        when:
        autoRegistration.performDeregistration('Test', registrationConfiguration, Mono.just(HttpStatus.OK), 'test-app', block)

        then:
        !autoRegistration.@registered.get()
        events.any { it.level == Level.INFO && it.formattedMessage == 'De-registered service [test-app] with Test' }
        !events.any { it.level == Level.ERROR }

        where:
        block << [true, false]
    }

    @Unroll
    void 'a failed de-registration is logged and resets the registration (block: #block)'() {
        when:
        autoRegistration.performDeregistration('Test', registrationConfiguration, Mono.error(new IllegalStateException('boom')), 'test-app', block)

        then:
        !autoRegistration.@registered.get()
        events.any { it.level == Level.ERROR && it.formattedMessage == 'Error occurred de-registering service [test-app] with Test: boom' }
        !events.any { it.formattedMessage.startsWith('De-registered service') }

        where:
        block << [true, false]
    }

    @Unroll
    void 'the de-registration waits for completion according to the fail-fast setting by default (fail-fast: #failFast)'() {
        given:
        registrationConfiguration.failFast = failFast
        Sinks.One<HttpStatus> deregistration = Sinks.one()

        when: 'it is de-registered on a thread that may block'
        CompletableFuture<Void> call = CompletableFuture.runAsync({
            autoRegistration.performDeregistration('Test', registrationConfiguration, deregistration.asMono(), 'test-app')
        }, executor)

        then: 'only a fail-fast de-registration waits for the discovery service'
        returnsBeforeCompletion(call) == !failFast
        autoRegistration.@registered.get()

        when: 'the discovery service answers'
        deregistration.tryEmitValue(HttpStatus.OK)
        call.get(5, TimeUnit.SECONDS)

        then:
        !autoRegistration.@registered.get()
        events.any { it.formattedMessage == 'De-registered service [test-app] with Test' }

        where:
        failFast << [true, false]
    }

    void 'a fail-fast de-registration on a non-blocking thread does not wait for completion by default'() {
        given:
        registrationConfiguration.failFast = true
        Sinks.One<HttpStatus> deregistration = Sinks.one()

        when: 'it is de-registered on a parallel scheduler thread, where blocking is not allowed'
        Mono.fromRunnable {
            autoRegistration.performDeregistration('Test', registrationConfiguration, deregistration.asMono(), 'test-app')
        }.subscribeOn(Schedulers.parallel()).block(Duration.ofSeconds(5))

        then: 'the call returned before the discovery service answered'
        autoRegistration.@registered.get()
        !events.any { it.level == Level.ERROR }

        when: 'the discovery service answers'
        deregistration.tryEmitValue(HttpStatus.OK)

        then:
        !autoRegistration.@registered.get()
        events.any { it.formattedMessage == 'De-registered service [test-app] with Test' }
        !events.any { it.level == Level.ERROR }
    }

    private static boolean returnsBeforeCompletion(CompletableFuture<?> call) {
        try {
            call.get(500, TimeUnit.MILLISECONDS)
            return true
        } catch (TimeoutException ignored) {
            return false
        }
    }

    static class TestAutoRegistration extends DiscoveryServiceAutoRegistration {

        TestAutoRegistration(RegistrationConfiguration registrationConfiguration) {
            super(registrationConfiguration)
        }

        @Override
        protected void pulsate(ServiceInstance instance, HealthStatus status) {
            // not used: the spec only exercises performDeregistration
        }

        @Override
        protected void deregister(ServiceInstance instance) {
            // not used: the spec only exercises performDeregistration
        }

        @Override
        protected void register(ServiceInstance instance) {
            // not used: the spec only exercises performDeregistration
        }
    }
}
