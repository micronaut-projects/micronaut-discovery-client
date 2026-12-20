package io.micronaut.discovery.consul.health

import io.micronaut.context.ApplicationContext
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.http.HttpResponse
import io.micronaut.context.annotation.Factory
import io.micronaut.context.annotation.Requires
import io.micronaut.discovery.consul.ConsulConfiguration
import io.micronaut.runtime.ApplicationConfiguration
import jakarta.inject.Singleton
import io.micronaut.discovery.consul.MockConsulServer
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.health.HealthStatus
import io.micronaut.management.health.indicator.HealthResult
import io.micronaut.runtime.server.EmbeddedServer
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

class ConsulHealthIndicatorSpec extends Specification {

    void "by default only the leader is reported"() {
        given:
        EmbeddedServer consulServer = ApplicationContext.run(EmbeddedServer, [(MockConsulServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run([
                'consul.client.host': consulServer.host,
                'consul.client.port': consulServer.port
        ])

        when:
        HealthResult result = Mono.from(context.getBean(ConsulHealthIndicator).result).block()

        then:
        result.name == 'consul'
        result.status == HealthStatus.UP
        result.details == [leader: 'localhost']

        cleanup:
        context?.close()
        consulServer?.close()
    }

    void "the catalog services and the registered service checks are reported when enabled"() {
        given:
        EmbeddedServer consulServer = ApplicationContext.run(EmbeddedServer, [(MockConsulServer.ENABLED): true])
        EmbeddedServer application = ApplicationContext.run(EmbeddedServer, [
                'consul.client.host'                 : consulServer.host,
                'consul.client.port'                 : consulServer.port,
                'consul.client.health-check-services': true,
                'consul.client.registration.tags'    : ['health'],
                'micronaut.application.name'         : 'health-service'
        ])
        ConsulClient consulClient = application.applicationContext.getBean(ConsulClient)
        ConsulHealthIndicator indicator = application.applicationContext.getBean(ConsulHealthIndicator)
        new PollingConditions(timeout: 10).eventually {
            assert Flux.from(consulClient.getInstances('health-service')).blockFirst().size() == 1
        }

        when:
        HealthResult result = Mono.from(indicator.result).block()
        Map<String, Object> details = result.details as Map<String, Object>

        then:
        result.status == HealthStatus.UP
        details.leader == 'localhost'
        (details.services as Map)['health-service'] == ['health']
        details.service.name == 'health-service'
        details.service.status == 'passing'
        details.service.instances.size() == 1
        details.service.instances[0].port == application.port
        details.service.instances[0].checks[0].status == 'passing'

        when: "the service check of the registered instance fails"
        Mono.from(consulClient.fail("service:health-service:${application.port}")).block()
        result = Mono.from(indicator.result).block()
        details = result.details as Map<String, Object>

        then: "the check status is reported but does not change the Consul status, to avoid a feedback loop with HTTP checks"
        result.status == HealthStatus.UP
        details.service.status == 'critical'
        details.service.instances[0].status == 'critical'
        details.service.instances[0].checks[0].status == 'critical'

        cleanup:
        application?.close()
        consulServer?.close()
    }

    void "an unreachable Consul agent is reported as DOWN"() {
        given:
        ApplicationContext context = ApplicationContext.run([
                'consul.client.host'                 : 'localhost',
                'consul.client.port'                 : 1,
                'consul.client.health-check-services': true,
                'micronaut.application.name'         : 'health-service'
        ])

        when:
        HealthResult result = Mono.from(context.getBean(ConsulHealthIndicator).result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).error

        cleanup:
        context.close()
    }
    void "an application supplying its own Consul client without Consul configuration reports the leader"() {
        given:
        ApplicationContext context = ApplicationContext.run(['spec.name': CUSTOM_CLIENT_SPEC])

        when:
        HealthResult result = Mono.from(context.getBean(ConsulHealthIndicator).result).block()

        then:
        !context.containsBean(ConsulConfiguration)
        result.status == HealthStatus.UP
        result.details == [leader: '10.0.0.1:8300']

        cleanup:
        context?.close()
    }

    void "failed catalog and service lookups are described by their type and status only"() {
        given: 'lookups failing with messages that name the Consul address and its credentials'
        def client = [
                status             : { -> Mono.just('localhost') },
                getServiceNames    : { -> Mono.error(new IllegalStateException('Connect to http://user:secret@consul.internal:8500 failed')) },
                findHealthyServices: { Object... args -> Mono.error(new HttpClientResponseException('Proxy Error from consul.internal', HttpResponse.serverError().status(599, 'Proxy Error'))) }
        ] as ConsulClient

        when:
        Map<String, Object> details = Mono.from(indicator(client).result).block().details as Map<String, Object>

        then:
        details['services-error'] == 'IllegalStateException'
        details['service-error'] == 'HttpClientResponseException: 599'
    }

    void "failed catalog and service lookups completing empty are reported as errors"() {
        given: 'the Micronaut Reactor HTTP client completes empty when Consul answers 404'
        def client = [
                status             : { -> Mono.just('localhost') },
                getServiceNames    : { -> Mono.empty() },
                findHealthyServices: { Object... args -> Mono.empty() }
        ] as ConsulClient

        when:
        Map<String, Object> details = Mono.from(indicator(client).result).block().details as Map<String, Object>

        then:
        details['services-error'] == 'Consul returned no catalog services'
        details['service-error'] == 'Consul returned no health entries for service [myapp]'
        !details.containsKey('services')
        !details.containsKey('service')
    }

    void "a leader lookup completing empty reports Consul as down"() {
        given: 'the Micronaut Reactor HTTP client completes empty when Consul answers 404'
        def client = [status: { -> Mono.empty() }] as ConsulClient

        when:
        HealthResult result = Mono.from(indicator(client).result).block()

        then:
        result.name == 'consul'
        result.status == HealthStatus.DOWN
        (result.details as Map).error.toString().contains('Consul returned no leader')
    }

    void "successful lookups answering an empty catalog and no instance report an unregistered service"() {
        given:
        def client = [
                status             : { -> Mono.just('localhost') },
                getServiceNames    : { -> Mono.just([:]) },
                findHealthyServices: { Object... args -> Mono.just([]) }
        ] as ConsulClient

        when:
        Map<String, Object> details = Mono.from(indicator(client).result).block().details as Map<String, Object>

        then:
        details.services == [:]
        (details.service as Map).status == 'not-registered'
        !details.containsKey('services-error')
        !details.containsKey('service-error')
    }

    private static ConsulHealthIndicator indicator(ConsulClient client) {
        def configuration = new ConsulConfiguration()
        configuration.healthCheckServices = true
        def applicationConfiguration = new ApplicationConfiguration()
        applicationConfiguration.name = 'myapp'
        new ConsulHealthIndicator(client, configuration, applicationConfiguration)
    }

    static final String CUSTOM_CLIENT_SPEC = 'ConsulHealthIndicatorCustomClientSpec'

    @Factory
    @Requires(property = 'spec.name', value = CUSTOM_CLIENT_SPEC)
    static class CustomConsulClientFactory {

        @Singleton
        ConsulClient consulClient() {
            [status: { -> Mono.just('10.0.0.1:8300') }] as ConsulClient
        }
    }
}
