package io.micronaut.discovery.consul.watch

import io.micronaut.context.ApplicationContext
import io.micronaut.core.io.socket.SocketUtils
import org.slf4j.event.Level
import spock.lang.Specification

import java.time.Duration

class WatchConfigurationBindingSpec extends Specification {

    void "test watch configuration defaults"() {
        when:
        def configuration = new WatchConfiguration()

        then:
        !configuration.isEnabled()
        configuration.getMaxRetryAttempts() == -1
        configuration.getRetryDelayMs() == WatchConfiguration.DEFAULT_RETRY_DELAY
        configuration.getMaxRetryDelay() == Duration.ofSeconds(30)
        configuration.getKvNotFoundLogLevel() == Level.INFO
    }

    void "test watch retry and log level properties are bound"() {
        given:
        def context = ApplicationContext.run(
                'micronaut.application.name': 'watch-binding',
                'consul.client.host': 'localhost',
                'consul.client.port': SocketUtils.findAvailableTcpPort(),
                'consul.client.watch.enabled': true,
                'consul.client.watch.max-retry-attempts': 7,
                'consul.client.watch.retry-delay-ms': 1500,
                'consul.client.watch.max-retry-delay': '2m',
                'consul.client.watch.kv-not-found-log-level': 'error'
        )

        when:
        def configuration = context.getBean(WatchConfiguration)

        then:
        configuration.isEnabled()
        configuration.getMaxRetryAttempts() == 7
        configuration.getRetryDelayMs() == 1500
        configuration.getMaxRetryDelay() == Duration.ofMinutes(2)
        configuration.getKvNotFoundLogLevel() == Level.ERROR

        cleanup:
        context.close()
    }

    void "test that the max retry delay must be at least one millisecond"() {
        when:
        new WatchConfiguration().setMaxRetryDelay(Duration.ofNanos(500_000))

        then:
        def e = thrown(io.micronaut.context.exceptions.ConfigurationException)
        e.message.contains("[consul.client.watch.max-retry-delay] must be at least 1ms")
    }

    void "test that the retry delay #property must be positive"() {
        when:
        ApplicationContext.run(
                'micronaut.application.name': 'watch-binding',
                'consul.client.host': 'localhost',
                'consul.client.port': SocketUtils.findAvailableTcpPort(),
                'consul.client.watch.enabled': true,
                ("consul.client.watch.$property".toString()): value
        ).withCloseable { it.getBean(WatchConfiguration) }

        then:
        def e = thrown(Exception)
        def messages = []
        for (Throwable t = e; t != null; t = t.cause) {
            messages << t.message
        }
        messages.any { it?.contains("[consul.client.watch.$property] must be") }

        where:
        property          | value
        'retry-delay-ms'  | -1
        'retry-delay-ms'  | 0
        'max-retry-delay' | '0s'
        'max-retry-delay' | '-1s'
    }
}
