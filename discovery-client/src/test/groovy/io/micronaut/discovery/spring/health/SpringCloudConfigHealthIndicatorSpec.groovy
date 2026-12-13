package io.micronaut.discovery.spring.health

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.micronaut.context.ApplicationContext
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.discovery.spring.MockSpringCloudConfigSecuredServer
import io.micronaut.discovery.spring.MockSpringCloudConfigServer
import io.micronaut.discovery.spring.config.SpringCloudClientConfiguration
import io.micronaut.discovery.spring.config.client.SpringCloudConfigClient
import io.micronaut.health.HealthStatus
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.management.health.indicator.HealthResult
import io.micronaut.runtime.ApplicationConfiguration
import io.micronaut.runtime.server.EmbeddedServer
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import spock.lang.Specification

class SpringCloudConfigHealthIndicatorSpec extends Specification {

    private static final Map<String, Object> FAST_RETRY = [
            'spring.cloud.config.config.retry-count': 1,
            'spring.cloud.config.config.retry-delay': '10ms'
    ]

    void "a reachable config server is reported as UP with the located property sources"() {
        given:
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run([
                'micronaut.application.name': 'myapp',
                'spring.cloud.config.enabled': true,
                'spring.cloud.config.uri'    : configServer.URL.toString()
        ], 'first')

        when:
        HealthResult result = Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()
        Map<String, Object> details = result.details as Map<String, Object>

        then:
        result.name == 'spring-cloud-config'
        result.status == HealthStatus.UP
        details.name == 'myapp'
        (details.profiles as String).split(',').contains('first')
        details['property-sources'] == ['myapp[first]', 'application[first]', 'myapp', 'application']

        cleanup:
        context?.close()
        configServer?.close()
    }

    void "the result is cached for the configured time-to-live"() {
        given:
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name'                   : 'myapp',
                'spring.cloud.config.enabled'                   : true,
                'spring.cloud.config.uri'                       : configServer.URL.toString(),
                'spring.cloud.config.health-check-time-to-live': ttl
        ])
        SpringCloudConfigHealthIndicator indicator = context.getBean(SpringCloudConfigHealthIndicator)

        when:
        HealthResult first = Mono.from(indicator.result).block()
        configServer.stop()
        HealthResult second = Mono.from(indicator.result).block()

        then:
        first.status == HealthStatus.UP
        second.status == secondStatus

        cleanup:
        context?.close()
        configServer?.close()

        where:
        ttl   | secondStatus
        '5m'  | HealthStatus.UP
        '0s'  | HealthStatus.DOWN
    }

    void "an unreachable config server is reported as DOWN"() {
        given:
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name': 'myapp',
                'spring.cloud.config.enabled': true,
                'spring.cloud.config.uri'    : 'http://localhost:1'
        ])

        when:
        HealthResult result = Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).error

        cleanup:
        context.close()
    }

    void "the error reported for a DOWN config server leaves out the server response and location"() {
        given:
        Logger logger = (Logger) LoggerFactory.getLogger(SpringCloudConfigHealthIndicator)
        Level level = logger.level
        ListAppender<ILoggingEvent> appender = new ListAppender<>()
        appender.start()
        logger.addAppender(appender)
        logger.level = Level.DEBUG
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigSecuredServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name' : 'myapp',
                'spring.cloud.config.enabled' : true,
                'spring.cloud.config.uri'     : "http://user:wrong-password@localhost:${configServer.port}".toString()
        ])

        when:
        HealthResult result = Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()
        String error = (result.details as Map).error

        then:
        result.status == HealthStatus.DOWN
        error ==~ /HttpClientResponseException: \d{3} .+/
        !(result.details as Map).toString().contains('wrong-password')
        !(result.details as Map).toString().contains("localhost:${configServer.port}")

        and: "the debug log describes the error the same way"
        appender.list*.formattedMessage.any { it.contains(error) }
        appender.list.every { it.throwableProxy == null }
        appender.list.every { !it.formattedMessage.contains("wrong-password") && !it.formattedMessage.contains("localhost:${configServer.port}") }

        cleanup:
        context?.close()
        configServer?.close()
        logger.detachAppender(appender)
        logger.level = level
    }

    void "a config server answering with a nonstandard status is reported as DOWN"() {
        given: 'a client failing with a status outside the standard ones, as the default client does for a 599 from a proxy'
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name' : 'myapp',
                'spring.cloud.config.enabled': true,
                'spring.cloud.config.uri'    : 'http://localhost:1'
        ])
        SpringCloudConfigClient client = Stub(SpringCloudConfigClient) {
            readValues(*_) >> Mono.error(new HttpClientResponseException('Proxy Error', HttpResponse.serverError().status(599, 'Proxy Error')))
        }
        SpringCloudConfigHealthIndicator indicator = new SpringCloudConfigHealthIndicator(client,
                context.getBean(SpringCloudClientConfiguration), context.getBean(ApplicationConfiguration), context.environment)

        when:
        HealthResult result = Mono.from(indicator.result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).error == 'HttpClientResponseException: 599'

        cleanup:
        context.close()
    }

    void "a configuration error of the client is reported as DOWN by its type only"() {
        given: 'a client failing with a configuration error whose message names the server and its credentials'
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name' : 'myapp',
                'spring.cloud.config.enabled': true,
                'spring.cloud.config.uri'    : 'http://localhost:1'
        ])
        SpringCloudConfigClient client = Stub(SpringCloudConfigClient) {
            readValues(*_) >> Mono.error(new ConfigurationException('Cannot read http://user:secret@config.internal'))
        }
        SpringCloudConfigHealthIndicator indicator = new SpringCloudConfigHealthIndicator(client,
                context.getBean(SpringCloudClientConfiguration), context.getBean(ApplicationConfiguration), context.environment)

        when:
        HealthResult result = Mono.from(indicator.result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).error == 'ConfigurationException'

        cleanup:
        context.close()
    }

    void "the configured credentials are used for the health check"() {
        given:
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigSecuredServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run(FAST_RETRY + [
                'micronaut.application.name' : 'myapp',
                'spring.cloud.config.enabled' : true,
                'spring.cloud.config.uri'     : configServer.URL.toString()
        ] + credentials)

        when:
        HealthResult result = Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()

        then:
        result.status == expectedStatus

        cleanup:
        context?.close()
        configServer?.close()

        where:
        credentials                                                                     | expectedStatus
        ['spring.cloud.config.username': 'user', 'spring.cloud.config.password': 'secured'] | HealthStatus.UP
        [:]                                                                             | HealthStatus.DOWN
    }

    void "conflicting authorization settings rejected by the configuration loader are reported as DOWN"() {
        given:
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigServer.ENABLED): true])
        ApplicationContext context = ApplicationContext.run([
                'micronaut.application.name'      : 'myapp',
                'spring.cloud.config.enabled'     : true,
                'spring.cloud.config.uri'         : configServer.URL.toString(),
                'spring.cloud.config.username'    : 'user',
                'spring.cloud.config.password'    : 'secret',
                'spring.cloud.config.bearer-token': 'token'
        ])

        when:
        HealthResult result = Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).toString().contains('Only one of')

        and: 'the details of the request are kept'
        (result.details as Map).name == 'myapp'
        (result.details as Map).profiles != null

        cleanup:
        context?.close()
        configServer?.close()
    }

    void "the indicator is exposed through the health endpoint"() {
        given:
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigServer.ENABLED): true])
        EmbeddedServer application = ApplicationContext.run(EmbeddedServer, [
                'micronaut.application.name'      : 'myapp',
                'spring.cloud.config.enabled'      : true,
                'spring.cloud.config.uri'          : configServer.URL.toString(),
                'endpoints.health.details-visible' : 'ANONYMOUS'
        ])
        HttpClient client = application.applicationContext.createBean(HttpClient, application.URL)

        when:
        Map body = client.toBlocking().retrieve(HttpRequest.GET('/health'), Map)

        then:
        body.details['spring-cloud-config'].status == 'UP'
        body.details['spring-cloud-config'].details.name == 'myapp'

        cleanup:
        client?.close()
        application?.close()
        configServer?.close()
    }

    void "the indicator is only present when the client is enabled and the health check is enabled"() {
        given:
        ApplicationContext context = ApplicationContext.run(config)

        expect:
        context.containsBean(SpringCloudConfigHealthIndicator) == present

        cleanup:
        context.close()

        where:
        config                                                                             | present
        [:]                                                                                | false
        ['spring.cloud.config.enabled': true]                                              | true
        ['spring.cloud.config.enabled': true, 'spring.cloud.config.health-check': false]   | false
    }
}
