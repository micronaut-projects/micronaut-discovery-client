package io.micronaut.discovery.consul.watch

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.read.ListAppender
import io.micronaut.context.env.PropertySourceReader
import io.micronaut.context.env.yaml.YamlPropertySourceLoader
import io.micronaut.discovery.consul.client.v1.KeyValue
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockedQueriesConsulClient
import io.micronaut.discovery.consul.client.v1.blockingqueries.BlockingQueriesConfiguration
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.http.client.exceptions.ReadTimeoutException
import org.slf4j.LoggerFactory
import reactor.core.publisher.Mono
import spock.lang.Specification
import spock.util.concurrent.AsyncConditions
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

class WatcherSpec extends Specification {

    private static Logger CLASS_LOGGER = (Logger) LoggerFactory.getLogger(AbstractWatcher.class)

    BlockedQueriesConsulClient consulClient = Mock()
    BlockingQueriesConfiguration blockingQueriesConfiguration = Mock()
    PropertiesChangeHandler propertiesChangeHandler = Mock()
    WatchConfiguration watchConfiguration = Mock()

    PropertySourceReader propertySourceReader = new YamlPropertySourceLoader()
    Base64.Encoder base64Encoder = Base64.getEncoder()

    Watcher watcher
    ListAppender<ILoggingEvent> listAppender

    def setup() {
        CLASS_LOGGER.setLevel(Level.INFO)
    }

    def cleanup() {
        if (listAppender != null) {
            CLASS_LOGGER.detachAppender(listAppender)
            listAppender.stop()
            listAppender = null
        }

        if (watcher != null) {
            // stop pending retries and polls, a WARN is logged if the watcher was not started
            watcher.stop()
        }
    }

    void "test that Configurations changes are published"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1234, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(4567, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        1 * consulClient.watchValues("path/to/yaml", false, null) >> Mono.just(List.of(keyValue)) // init
        2 * consulClient.watchValues("path/to/yaml", false, 1234) >>> [
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(List.of(keyValue)), // no change
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(List.of(newKeyValue)) // change
        ]

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        1 * propertiesChangeHandler.handleChanges(
                "path/to/yaml",
                {
                    Map<String, Object> previous ->
                        conditions.evaluate {
                            verifyAll {
                                previous.size() == 1
                                previous.get("foo.bar") == "value"
                            }
                        }
                },
                {
                    Map<String, Object> next ->
                        conditions.evaluate {
                            verifyAll {
                                next.size() == 1
                                next.get("foo.bar") == "value_2"
                            }
                        }
                }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that Configuration handle null KV"() {
        given:
        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        when:
        def value = watcher.readValue(null)

        then:
        value.isEmpty()
    }

    void "test that Native changes are published"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new NativeWatcher(List.of("path/to/"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, watchConfiguration)

        def previousKeyValue1 = new KeyValue(12, "path/to/foo.bar", base64Encoder.encodeToString("value_a".getBytes()))
        def previousKeyValue2 = new KeyValue(34, "path/to/other.key", base64Encoder.encodeToString("value_b".getBytes()))
        def previousKvs = new ArrayList<>(List.of(previousKeyValue1, previousKeyValue2))

        def nextKeyValue1 = new KeyValue(56, "path/to/foo.bar", base64Encoder.encodeToString("value_c".getBytes()))
        def nextKeyValue2 = new KeyValue(78, "path/to/other.key", base64Encoder.encodeToString("value_b".getBytes()))
        def nextKvs = new ArrayList<>(List.of(nextKeyValue1, nextKeyValue2))

        1 * consulClient.watchValues("path/to/", true, null) >> Mono.just(previousKvs) // init
        2 * consulClient.watchValues("path/to/", true, 34) >>> [
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(previousKvs), // no change
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(nextKvs) // change
        ]

        _ * consulClient.watchValues("path/to/", true, 78) >> Mono.delay(Duration.ofSeconds(10))
                .thenReturn(nextKvs) // no change

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        1 * propertiesChangeHandler.handleChanges(
                "path/to/",
                { previous ->
                    conditions.evaluate {
                        verifyAll {
                            previous.size() == 2
                            previous.get("foo.bar") == "value_a"
                            previous.get("other.key") == "value_b"
                        }
                    }
                },
                { next ->
                    conditions.evaluate {
                        verifyAll {
                            next.size() == 2
                            next.get("foo.bar") == "value_c"
                            next.get("other.key") == "value_b"
                        }
                    }
                }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that Native watcher uses delimited recursive path for namespace watch"() {
        given:
        watcher = new NativeWatcher(List.of("path/to/application"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, watchConfiguration)
        def keyValue = new KeyValue(1234, "path/to/application/message", base64Encoder.encodeToString("value".getBytes()))

        1 * consulClient.watchValues("path/to/application/", true, null) >> Mono.just(List.of(keyValue))
        _ * blockingQueriesConfiguration.getDelayDuration() >> Duration.ofSeconds(5)

        when:
        watcher.start()

        then:
        0 * propertiesChangeHandler._
    }

    void "test that Native handle null KV"() {
        given:
        watcher = new NativeWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, watchConfiguration)

        when:
        def value = watcher.readValue(null)

        then:
        value.isEmpty()
    }

    void "test that configuration read errors are logged and the watch continues"() {
        given:
        def conditions = new PollingConditions(timeout: 5)
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.ERROR)

        watcher = new ConfigurationsWatcher(List.of("path/to/global_error"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(0, "path/to/global_error", "")
        def newKeyValue = new KeyValue(1, "path/to/global_error", "incorrect data")
        1 * consulClient.watchValues("path/to/global_error", false, null) >> Mono.just(List.of(keyValue)) // init
        1 * consulClient.watchValues("path/to/global_error", false, 0) >> Mono.just(List.of(newKeyValue)) // change
        // the watch continues, blocking on the index of the value that could not be read
        _ * consulClient.watchValues("path/to/global_error", false, 1) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> 0

        when:
        watcher.start()

        then:
        conditions.eventually {
            assert listAppender.list.size() == 1
            def loggingEvent = listAppender.list.get(0)
            // neither the message nor the stack trace of the parser error, which may quote the configuration, is logged
            assert loggingEvent.getFormattedMessage() == "Unable to read the configuration of kvPath=path/to/global_error (java.lang.IllegalArgumentException), waiting for its next change"
            assert loggingEvent.getThrowableProxy() == null
        }

        0 * propertiesChangeHandler._
        0 * watchConfiguration.getRetryDelayMs()
    }

    void "test that client NOT_FOUND errors are handled with configured Log Level"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.WARN)

        watcher = new ConfigurationsWatcher(List.of("path/to/NOT_FOUND"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = Mock(HttpClientResponseException)
        _ * exception.getStatus() >> HttpStatus.NOT_FOUND
        (2.._) * consulClient.watchValues("path/to/NOT_FOUND", false, null) >> Mono.error(exception)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(50)
        watchConfiguration.getKvNotFoundLogLevel() >> org.slf4j.event.Level.WARN

        when:
        watcher.start()

        then: "the missing path keeps being polled, but is logged only once"
        Thread.sleep(500)
        def logs = listAppender.list.stream()
                .filter(event -> Level.WARN == event.getLevel())
                .toList()
        logs.size() == 1
        def loggingEvent = logs.get(0)
        loggingEvent.getFormattedMessage() == "No KV found with kvPath=path/to/NOT_FOUND, checking again every 50ms"
        ((ThrowableProxy) loggingEvent.getThrowableProxy()) == null

        and:
        0 * propertiesChangeHandler._
    }

    void "test that client http errors are handled"() {
        given:
        def conditions = new PollingConditions(timeout: 5)
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.ERROR)

        watcher = new ConfigurationsWatcher(List.of("path/to/http_error"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = Mock(HttpClientResponseException)
        1 * exception.getStatus() >> HttpStatus.INTERNAL_SERVER_ERROR
        1 * consulClient.watchValues("path/to/http_error", false, null) >> Mono.error(exception)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> 0

        when:
        watcher.start()

        then:
        conditions.eventually {
            def logs = listAppender.list.stream()
                    .filter(event -> Level.ERROR == event.getLevel())
                    .toList()
            assert logs.size() == 1
            def loggingEvent = logs.get(0)
            assert loggingEvent.getFormattedMessage() == "Max retry attempts 0 reached, stopping watching path=path/to/http_error"
            assert ((ThrowableProxy) loggingEvent.getThrowableProxy()) != null
            assert ((ThrowableProxy) loggingEvent.getThrowableProxy()).getThrowable() == exception
        }

        and:
        0 * propertiesChangeHandler._
        0 * watchConfiguration.getRetryDelayMs()
    }

    void "test that client timeout errors are handled"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.WARN)

        watcher = new ConfigurationsWatcher(List.of("path/to/timeout"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = ReadTimeoutException.TIMEOUT_EXCEPTION
        2 * consulClient.watchValues("path/to/timeout", false, null) >> Mono.error(exception)
        _ * blockingQueriesConfiguration.getDelayDuration() >>> [Duration.ZERO, Duration.ofSeconds(5), Duration.ofSeconds(5)]

        when:
        watcher.start()

        then:
        Thread.sleep(500)
        watcher.stop()
        def logs = listAppender.list.stream()
                .filter(event -> Level.WARN == event.getLevel())
                .toList()
        logs.size() == 1
        def loggingEvent = logs.get(0)
        loggingEvent.getFormattedMessage() == "Timeout for kvPath=path/to/timeout"
        ((ThrowableProxy) loggingEvent.getThrowableProxy()) == null

        and:
        0 * propertiesChangeHandler._
    }

    void "test that other client errors are handled"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.ERROR)

        watcher = new ConfigurationsWatcher(List.of("path/to/error_other"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = new RuntimeException("boom")
        1 * consulClient.watchValues("path/to/error_other", false, null) >> Mono.error(exception)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> 0

        when:
        watcher.start()

        then:
        Thread.sleep(500)
        def logs = listAppender.list.stream()
                .filter(event -> Level.ERROR == event.getLevel())
                .toList()
        logs.size() == 1
        def loggingEvent = logs.get(0)
        loggingEvent.getFormattedMessage() == "Max retry attempts 0 reached, stopping watching path=path/to/error_other"
        ((ThrowableProxy) loggingEvent.getThrowableProxy()) != null
        ((ThrowableProxy) loggingEvent.getThrowableProxy()).getThrowable() == exception

        and:
        0 * propertiesChangeHandler._
        0 * watchConfiguration.getRetryDelayMs()
    }

    void "test that an Exception is thrown when Watcher is already started"() {
        given:
        watcher = new ConfigurationsWatcher(List.of(), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        when:
        watcher.start()
        watcher.start()

        then:
        def caughtException = thrown(IllegalStateException)
        caughtException.message == "Watcher is already started"

        and:
        0 * consulClient._
        0 * blockingQueriesConfiguration._
        0 * propertiesChangeHandler._
    }

    void "test that ERROR are logged and watcher is stopped when and exception occurs during start"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)

        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = new RuntimeException("boom")
        1 * consulClient.watchValues("path/to/yaml", false, null) >> { throw exception }
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        when:
        watcher.start()

        then:
        def logs = listAppender.list.stream()
                .filter(event -> Level.ERROR == event.getLevel())
                .toList()
        logs.size() == 1
        def loggingEvent = logs.get(0)
        loggingEvent.getFormattedMessage() == "Error watching configurations: boom"
        with((ThrowableProxy) loggingEvent.getThrowableProxy()) {
            it.getThrowable() == exception
        }

        and:
        0 * propertiesChangeHandler._
    }

    void "test that WARN are logged when stopping a not started watcher"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.WARN)

        watcher = new ConfigurationsWatcher(List.of(), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        when:
        watcher.stop()

        then:
        def logs = listAppender.list.stream()
                .filter(event -> Level.WARN == event.getLevel())
                .toList()
        logs.size() == 1
        def loggingEvent = logs.get(0)
        loggingEvent.getFormattedMessage() == "You tried to stop an unstarted Watcher"

        and:
        0 * consulClient._
        0 * blockingQueriesConfiguration._
        0 * propertiesChangeHandler._
    }

    void "test that stopping Watcher dispose all subscriptions"() {
        given:
        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)
        def keyValue = new KeyValue(1234, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value".getBytes()))

        // fixme mock result to check the dispose call ?
        1 * consulClient.watchValues("path/to/yaml", false, null) >> Mono.delay(Duration.ofMillis(200))
                .thenReturn(List.of(keyValue))

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        when:
        watcher.start()
        watcher.stop()

        then:
        0 * propertiesChangeHandler._
        // fixme check that Disposable#dispose() is called
    }

    void "test that watch is retry when an error occurs"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = Mock(HttpClientResponseException)
        2 * exception.getStatus() >> HttpStatus.INTERNAL_SERVER_ERROR
        def keyValue = new KeyValue(1234, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(4567, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        2 * consulClient.watchValues("path/to/yaml", false, null) >> Mono.error(exception)
        1 * consulClient.watchValues("path/to/yaml", false, null) >> Mono.just(List.of(keyValue)) // init
        2 * consulClient.watchValues("path/to/yaml", false, 1234) >>> [
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(List.of(keyValue)), // no change
                Mono.delay(Duration.ofMillis(200))
                        .thenReturn(List.of(newKeyValue)) // change
        ]

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> 2
        watchConfiguration.getRetryDelayMs() >> 200
        watchConfiguration.getMaxRetryDelay() >> Duration.ofSeconds(30)

        1 * propertiesChangeHandler.handleChanges(
                "path/to/yaml",
                {
                    Map<String, Object> previous ->
                        conditions.evaluate {
                            verifyAll {
                                previous.size() == 1
                                previous.get("foo.bar") == "value"
                            }
                        }
                },
                {
                    Map<String, Object> next ->
                        conditions.evaluate {
                            verifyAll {
                                next.size() == 1
                                next.get("foo.bar") == "value_2"
                            }
                        }
                }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that error is handled when max retries is reached"() {
        given:
        listAppender = new ListAppender<ILoggingEvent>()
        listAppender.start()
        CLASS_LOGGER.addAppender(listAppender)
        CLASS_LOGGER.setLevel(Level.WARN)

        watcher = new ConfigurationsWatcher(List.of("path/to/too_much_error"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = Mock(HttpClientResponseException)
        4 * exception.getStatus() >> HttpStatus.INTERNAL_SERVER_ERROR
        4 * consulClient.watchValues("path/to/too_much_error", false, null) >> Mono.error(exception)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> 3
        watchConfiguration.getRetryDelayMs() >> 50
        watchConfiguration.getMaxRetryDelay() >> Duration.ofSeconds(30)

        when:
        watcher.start()

        then:
        new PollingConditions(timeout: 5).eventually {
            assert listAppender.list.stream().filter(event -> Level.ERROR == event.getLevel()).count() == 1
        }

        def retryLogs = listAppender.list.stream()
                .filter(event -> Level.WARN == event.getLevel())
                .toList()
        retryLogs.size() == 3

        final def delays = new ArrayList<Long>()
        for (int i = 0; i < 3; i++) {
            def iLoggingEvent = retryLogs.get(i)
            assert iLoggingEvent.getMessage() == "Error watching kvPath={}, retrying watch ({}/{}) after delay={}ms: {}"
            def array = iLoggingEvent.getArgumentArray()
            assert array.size() == 5
            assert array[0] == "path/to/too_much_error"
            assert array[1] == i + 1
            assert array[2] == 3
            delays.add(array[3] as Long)
        }
        delays[0] < delays[1]
        delays[1] < delays[2]

        def errorLogs = listAppender.list.stream()
                .filter(event -> Level.ERROR == event.getLevel())
                .toList()
        errorLogs.size() == 1
        def loggingEvent = errorLogs.get(0)
        loggingEvent.getFormattedMessage() == "Max retry attempts 3 reached, stopping watching path=path/to/too_much_error"
        ((ThrowableProxy) loggingEvent.getThrowableProxy()) != null
        ((ThrowableProxy) loggingEvent.getThrowableProxy()).getThrowable() == exception

        and:
        0 * propertiesChangeHandler._
    }

    void "test that watch keeps retrying by default and resumes once Consul is back"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/outage"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = new RuntimeException("Connection refused")
        def keyValue = new KeyValue(1234, "path/to/outage", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(12, "path/to/outage", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        // Consul goes down while blocking on the known index
        1 * consulClient.watchValues("path/to/outage", false, 1234) >> Mono.error(exception)
        // more failures than the 4.7.x default of 3 retries, the index is reset as Consul may have been recreated
        8 * consulClient.watchValues("path/to/outage", false, null) >>> [
                Mono.just(List.of(keyValue)), // init
                Mono.error(exception),
                Mono.error(exception),
                Mono.error(exception),
                Mono.error(exception),
                Mono.error(exception),
                Mono.error(exception),
                Mono.just(List.of(newKeyValue)) // Consul is back, with a lower index
        ]
        _ * consulClient.watchValues("path/to/outage", false, 12) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> WatchConfiguration.DEFAULT_MAX_RETRIES
        watchConfiguration.getRetryDelayMs() >> 5
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(20)

        1 * propertiesChangeHandler.handleChanges(
                "path/to/outage",
                { Map<String, Object> previous -> conditions.evaluate { assert previous == ["foo.bar": "value"] } },
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that a missing KV path keeps being watched once created"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/created_later"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = Mock(HttpClientResponseException)
        _ * exception.getStatus() >> HttpStatus.NOT_FOUND
        def keyValue = new KeyValue(1234, "path/to/created_later", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(4567, "path/to/created_later", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        // the path does not exist yet, then is created
        3 * consulClient.watchValues("path/to/created_later", false, null) >>> [
                Mono.error(exception),
                Mono.error(exception),
                Mono.just(List.of(keyValue))
        ]
        1 * consulClient.watchValues("path/to/created_later", false, 1234) >> Mono.just(List.of(newKeyValue))
        _ * consulClient.watchValues("path/to/created_later", false, 4567) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(20)
        watchConfiguration.getKvNotFoundLogLevel() >> org.slf4j.event.Level.INFO

        // the creation itself is not published as no PropertySource has been loaded at startup, but later changes are
        1 * propertiesChangeHandler.handleChanges(
                "path/to/created_later",
                { Map<String, Object> previous -> conditions.evaluate { assert previous == ["foo.bar": "value"] } },
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
        watcher.isWatching()
    }

    void "test that a missing exact key is polled although Consul returns keys sharing its prefix"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("config/application"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def sibling = new KeyValue(1000, "config/application,prod", base64Encoder.encodeToString("foo.bar: prod".getBytes()))
        def keyValue = new KeyValue(1234, "config/application", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(4567, "config/application", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        // Consul treats the key query as a prefix query, so only the sibling is returned until the key is created
        3 * consulClient.watchValues("config/application", false, null) >>> [
                Mono.just(List.of(sibling)),
                Mono.just(List.of(sibling)),
                Mono.just(List.of(sibling, keyValue))
        ]
        1 * consulClient.watchValues("config/application", false, 1234) >> Mono.just(List.of(sibling, newKeyValue))
        _ * consulClient.watchValues("config/application", false, 4567) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(20)
        watchConfiguration.getKvNotFoundLogLevel() >> org.slf4j.event.Level.INFO

        1 * propertiesChangeHandler.handleChanges(
                "config/application",
                { Map<String, Object> previous -> conditions.evaluate { assert previous == ["foo.bar": "value"] } },
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
        watcher.isWatching()
    }

    void "test that a malformed configuration keeps the last valid one until it is corrected"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/malformed"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def valid = new KeyValue(1, "path/to/malformed", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def malformed = new KeyValue(2, "path/to/malformed", base64Encoder.encodeToString("foo.bar: [value".getBytes()))
        def corrected = new KeyValue(3, "path/to/malformed", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        1 * consulClient.watchValues("path/to/malformed", false, null) >> Mono.just(List.of(valid))
        1 * consulClient.watchValues("path/to/malformed", false, 1) >> Mono.just(List.of(malformed))
        // the next query blocks on the index of the malformed value rather than looping on it
        2 * consulClient.watchValues("path/to/malformed", false, 2) >>> [
                Mono.just(List.of(malformed)), // blocking query timed out without change
                Mono.just(List.of(corrected))
        ]
        _ * consulClient.watchValues("path/to/malformed", false, 3) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // the changes are computed from the last valid configuration
        1 * propertiesChangeHandler.handleChanges(
                "path/to/malformed",
                { Map<String, Object> previous -> conditions.evaluate { assert previous == ["foo.bar": "value"] } },
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } }, _)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that the first value read after an outage is reconciled with the configuration loaded at startup"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/early_outage"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def exception = new RuntimeException("Connection refused")
        def keyValue = new KeyValue(12, "path/to/early_outage", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        // Consul goes down before the first successful watch, the bootstrap loaded foo.bar=value
        3 * consulClient.watchValues("path/to/early_outage", false, null) >>> [
                Mono.error(exception),
                Mono.error(exception),
                Mono.just(List.of(keyValue))
        ]
        _ * consulClient.watchValues("path/to/early_outage", false, 12) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> WatchConfiguration.DEFAULT_MAX_RETRIES
        watchConfiguration.getRetryDelayMs() >> 5
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(20)

        // the value read is reconciled with the configuration loaded at startup
        1 * propertiesChangeHandler.reconcile(
                "path/to/early_outage",
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } },
                _) >> true
        0 * propertiesChangeHandler.handleChanges(*_)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that a pending retry is cancelled when the watcher is stopped"() {
        given:
        def polling = new PollingConditions(timeout: 5)
        watcher = new ConfigurationsWatcher(List.of("path/to/stopped"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> WatchConfiguration.DEFAULT_MAX_RETRIES
        watchConfiguration.getRetryDelayMs() >> 300
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(300)
        // the request is built when it is scheduled, and sent when the delay has elapsed
        def built = new java.util.concurrent.atomic.AtomicInteger()
        def sent = new java.util.concurrent.atomic.AtomicInteger()
        consulClient.watchValues("path/to/stopped", false, null) >> {
            built.incrementAndGet()
            Mono.defer {
                sent.incrementAndGet()
                Mono.error(new RuntimeException("Connection refused"))
            }
        }

        when: "the watcher is stopped once the retry is scheduled, before its delay has elapsed"
        watcher.start()
        polling.eventually { assert built.get() == 2 }
        watcher.stop()
        watcher = null
        Thread.sleep(600)

        then: "only the initial request has been sent"
        sent.get() == 1
        built.get() == 2
        0 * propertiesChangeHandler._
    }

    void "test that the jittered retry delay does not exceed the maximum delay"() {
        given:
        watcher = new ConfigurationsWatcher(List.of("path/to/jitter"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)
        watchConfiguration.getRetryDelayMs() >> 500
        watchConfiguration.getMaxRetryDelay() >> Duration.ofSeconds(30)

        when:
        def delays = (1..200).collect { watcher.calculateRetryDelay(20L) as Duration }

        then: "the backoff has reached the cap, the jitter only lowers the delay"
        delays.every { it <= Duration.ofSeconds(30) && it >= Duration.ofMillis(22_500) }
        delays.any { it < Duration.ofSeconds(30) }
    }

    void "test that a malformed first read is reconciled with the configuration loaded at startup once corrected"() {
        given:
        def conditions = new AsyncConditions()

        watcher = new ConfigurationsWatcher(List.of("path/to/malformed_first"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        // the bootstrap loaded valid YAML, the key became malformed before the first read
        def malformed = new KeyValue(2, "path/to/malformed_first", base64Encoder.encodeToString("foo.bar: [value".getBytes()))
        def corrected = new KeyValue(3, "path/to/malformed_first", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))

        1 * consulClient.watchValues("path/to/malformed_first", false, null) >> Mono.just(List.of(malformed))
        1 * consulClient.watchValues("path/to/malformed_first", false, 2) >> Mono.just(List.of(corrected))
        _ * consulClient.watchValues("path/to/malformed_first", false, 3) >> Mono.never()

        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // the malformed value is never used as the reference of the changes
        0 * propertiesChangeHandler.handleChanges(*_)
        1 * propertiesChangeHandler.reconcile(
                "path/to/malformed_first",
                { Map<String, Object> next -> conditions.evaluate { assert next == ["foo.bar": "value_2"] } },
                _) >> true

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that stopping waits for a change being published and nothing is published or watched after"() {
        given:
        def polling = new PollingConditions(timeout: 5)
        watcher = new ConfigurationsWatcher(List.of("path/to/stopping"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1, "path/to/stopping", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(2, "path/to/stopping", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))
        1 * consulClient.watchValues("path/to/stopping", false, null) >> Mono.just(List.of(keyValue))
        1 * consulClient.watchValues("path/to/stopping", false, 1) >> Mono.just(List.of(newKeyValue))
        def sentAfterChange = new java.util.concurrent.atomic.AtomicInteger()
        _ * consulClient.watchValues("path/to/stopping", false, 2) >> Mono.defer {
            sentAfterChange.incrementAndGet()
            Mono.never()
        }
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // the change is parsed, then its publication blocks until released
        def publishing = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        1 * propertiesChangeHandler.handleChanges("path/to/stopping", _, _, _) >> {
            publishing.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }

        when: "the watcher is stopped while the change is being published"
        watcher.start()
        assert publishing.await(5, java.util.concurrent.TimeUnit.SECONDS)
        def stopped = new java.util.concurrent.atomic.AtomicBoolean()
        def stopping = Thread.start {
            watcher.stop()
            stopped.set(true)
        }
        Thread.sleep(200)

        then: "stopping waits for the publication"
        !stopped.get()

        when:
        release.countDown()
        stopping.join(5000)
        def sentWhenStopped = sentAfterChange.get()
        Thread.sleep(200)

        then: "the watcher is stopped with no value kept and no new request sent"
        stopped.get()
        !watcher.isWatching()
        watcher.kvHolder.isEmpty()
        sentAfterChange.get() == sentWhenStopped

        cleanup:
        release.countDown()
        watcher = null
    }

    void "test that a listener stopping the watcher while a change is published leaves it stopped"() {
        given:
        def stoppedByListener = new java.util.concurrent.CountDownLatch(1)
        watcher = new ConfigurationsWatcher(List.of("path/to/listener_stop"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1, "path/to/listener_stop", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(2, "path/to/listener_stop", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))
        1 * consulClient.watchValues("path/to/listener_stop", false, null) >> Mono.just(List.of(keyValue))
        1 * consulClient.watchValues("path/to/listener_stop", false, 1) >> Mono.just(List.of(newKeyValue))
        0 * consulClient.watchValues("path/to/listener_stop", false, 2)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // a listener of the refresh event stops the watcher, e.g. when the context is closed
        1 * propertiesChangeHandler.handleChanges("path/to/listener_stop", _, _, _) >> {
            watcher.stop()
            stoppedByListener.countDown()
        }

        when:
        watcher.start()

        then: "the stop does not wait for the callback it is called from"
        stoppedByListener.await(5, java.util.concurrent.TimeUnit.SECONDS)

        when:
        Thread.sleep(200)

        then: "no value is kept and the next change is not watched"
        !watcher.isWatching()
        watcher.kvHolder.isEmpty()
    }

    void "test that the next blocking query is cancelled when the watcher is stopped"() {
        given:
        // no path is watched on start, the path is watched below with no delay at all
        watcher = new ConfigurationsWatcher(List.of(), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1, "path/to/cancelled", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def successorRegistered = new java.util.concurrent.CountDownLatch(1)
        def subscribed = new java.util.concurrent.atomic.AtomicBoolean()
        def cancelled = new java.util.concurrent.atomic.AtomicBoolean()
        // the first subscription is held open after its response until the next query is registered, so that it
        // returns, and is recorded, only after its successor
        1 * consulClient.watchValues("path/to/cancelled", false, null) >> Mono.just(List.of(keyValue))
                .doAfterTerminate { assert successorRegistered.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        1 * consulClient.watchValues("path/to/cancelled", false, 1) >> Mono.never()
                .doOnSubscribe { subscribed.set(true); successorRegistered.countDown() }
                .doOnCancel { cancelled.set(true) }
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        when:
        watcher.start()
        def watchKvPath = AbstractWatcher.getDeclaredMethod("watchKvPath", String, Mono)
        watchKvPath.accessible = true
        watchKvPath.invoke(watcher, "path/to/cancelled", Mono.just(0L))

        then: "the first subscription returned once its successor was registered, and left it live"
        subscribed.get()
        !cancelled.get()

        when:
        watcher.stop()

        then:
        cancelled.get()
        !watcher.isWatching()

        cleanup:
        watcher = null
    }

    void "test that a failed refresh of an imported configuration is retried when the same value is read again"() {
        given:
        def conditions = new AsyncConditions(2)
        watcher = new ConfigurationsWatcher(List.of("path/to/refresh_failed"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(12, "path/to/refresh_failed", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))
        // Consul is down before the first read, so the first value read is reconciled
        2 * consulClient.watchValues("path/to/refresh_failed", false, null) >>> [
                Mono.error(new RuntimeException("Connection refused")),
                Mono.just(List.of(keyValue))
        ]
        // the value has not changed when it is read again
        _ * consulClient.watchValues("path/to/refresh_failed", false, 12) >>> [
                Mono.just(List.of(keyValue)),
                Mono.never()
        ]
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        watchConfiguration.getMaxRetryAttempts() >> WatchConfiguration.DEFAULT_MAX_RETRIES
        watchConfiguration.getRetryDelayMs() >> 5
        watchConfiguration.getMaxRetryDelay() >> Duration.ofMillis(20)

        // the first refresh of the import fails, the second succeeds
        1 * propertiesChangeHandler.reconcile("path/to/refresh_failed", _, _) >> { args ->
            (args[2] as Runnable).run()
            conditions.evaluate {}
            true
        }
        1 * propertiesChangeHandler.reconcile("path/to/refresh_failed", _, _) >> {
            conditions.evaluate {}
            true
        }
        0 * propertiesChangeHandler.handleChanges(*_)

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that refreshes run only while the watcher is watching"() {
        given:
        def watcher = new ConfigurationsWatcher(List.of("path/to/scope"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)
        this.watcher = watcher
        consulClient.watchValues("path/to/scope", false, null) >> Mono.never()
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO
        def runs = new java.util.concurrent.atomic.AtomicInteger()

        when: "a task is bound before the watcher is started"
        watcher.bindToWatch { runs.incrementAndGet() }.run()

        then:
        runs.get() == 0

        when:
        watcher.start()
        watcher.bindToWatch { runs.incrementAndGet() }.run()

        then:
        runs.get() == 1

        when: "a refresh is queued, then the watcher is stopped and started again before the refresh runs"
        Runnable queued = watcher.bindToWatch { runs.incrementAndGet() }
        watcher.stop()
        watcher.start()
        queued.run()

        then: "the refresh of the stopped watch does not run"
        runs.get() == 1

        when:
        watcher.bindToWatch { runs.incrementAndGet() }.run()

        then: "the refreshes of the new watch run"
        runs.get() == 2

        when:
        Runnable afterStop = watcher.bindToWatch { runs.incrementAndGet() }
        watcher.stop()
        this.watcher = null
        afterStop.run()

        then:
        runs.get() == 2
    }

    void "test that a failed refresh of an import changed after its first read is retried when the same value is read again"() {
        given:
        def conditions = new AsyncConditions()
        watcher = new ConfigurationsWatcher(List.of("path/to/imported"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1, "path/to/imported", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def changedKeyValue = new KeyValue(2, "path/to/imported", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))
        1 * consulClient.watchValues("path/to/imported", false, null) >> Mono.just(List.of(keyValue))
        1 * consulClient.watchValues("path/to/imported", false, 1) >> Mono.just(List.of(changedKeyValue))
        // the value has not changed when it is read again
        _ * consulClient.watchValues("path/to/imported", false, 2) >>> [
                Mono.just(List.of(changedKeyValue)),
                Mono.never()
        ]
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // the refresh of the import fails after the change
        1 * propertiesChangeHandler.handleChanges("path/to/imported", ["foo.bar": "value"], ["foo.bar": "value_2"], _) >> { args ->
            (args[3] as Runnable).run()
        }
        // so it is attempted again with the next read
        1 * propertiesChangeHandler.reconcile("path/to/imported", ["foo.bar": "value_2"], _) >> {
            conditions.evaluate {}
            true
        }

        when:
        watcher.start()

        then:
        conditions.await(5)
    }

    void "test that a change is processed off the thread that emits the Consul response"() {
        given: "responses emitted on a thread of their own, like the HTTP event loop"
        def emitter = reactor.core.scheduler.Schedulers.newSingle("consul-response")
        def processedOn = new spock.util.concurrent.BlockingVariable<String>(5)
        watcher = new ConfigurationsWatcher(List.of("path/to/thread"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)

        def keyValue = new KeyValue(1, "path/to/thread", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        def newKeyValue = new KeyValue(2, "path/to/thread", base64Encoder.encodeToString("foo.bar: value_2".getBytes()))
        1 * consulClient.watchValues("path/to/thread", false, null) >> Mono.just(List.of(keyValue)).publishOn(emitter)
        1 * consulClient.watchValues("path/to/thread", false, 1) >> Mono.just(List.of(newKeyValue)).publishOn(emitter)
        _ * consulClient.watchValues("path/to/thread", false, 2) >> Mono.never()
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        1 * propertiesChangeHandler.handleChanges("path/to/thread", _, _, _) >> {
            processedOn.set(Thread.currentThread().name)
        }

        when:
        watcher.start()

        then: "a publication waiting for a refresh of the imported configuration does not hold that thread"
        !processedOn.get().startsWith("consul-response")

        cleanup:
        emitter.dispose()
    }

    void "test that a path being processed when a listener of another path stops the watcher publishes nothing"() {
        given:
        def bParsing = new java.util.concurrent.CountDownLatch(1)
        def aStopped = new java.util.concurrent.CountDownLatch(1)
        // the parsing of the change of path b waits until the listener of path a has stopped the watcher
        def reader = new YamlPropertySourceLoader() {
            @Override
            Map<String, Object> read(String name, byte[] bytes) throws IOException {
                if (new String(bytes).contains("blocked")) {
                    bParsing.countDown()
                    aStopped.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return super.read(name, bytes)
            }
        }
        watcher = new ConfigurationsWatcher(List.of("path/to/a", "path/to/b"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, reader, watchConfiguration)

        1 * consulClient.watchValues("path/to/a", false, null) >> Mono.just(List.of(new KeyValue(1, "path/to/a", base64Encoder.encodeToString("a: value".getBytes()))))
        // the change of path a is only answered once the change of path b is being parsed, so path a cannot hold the
        // publication lock while path b records its initial value
        1 * consulClient.watchValues("path/to/a", false, 1) >> Mono.fromCallable {
            assert bParsing.await(5, java.util.concurrent.TimeUnit.SECONDS)
            List.of(new KeyValue(2, "path/to/a", base64Encoder.encodeToString("a: value_2".getBytes())))
        }.subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
        1 * consulClient.watchValues("path/to/b", false, null) >> Mono.just(List.of(new KeyValue(1, "path/to/b", base64Encoder.encodeToString("b: value".getBytes()))))
        1 * consulClient.watchValues("path/to/b", false, 1) >> Mono.just(List.of(new KeyValue(2, "path/to/b", base64Encoder.encodeToString("b: blocked".getBytes()))))
        0 * consulClient.watchValues(_, false, 2)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ZERO

        // a listener of the changes of path a stops the watcher while the change of path b is parsed
        1 * propertiesChangeHandler.handleChanges("path/to/a", _, _, _) >> {
            assert bParsing.await(5, java.util.concurrent.TimeUnit.SECONDS)
            watcher.stop()
            aStopped.countDown()
        }

        when:
        watcher.start()

        then:
        aStopped.await(5, java.util.concurrent.TimeUnit.SECONDS)

        when:
        Thread.sleep(300)

        then: "the change of path b, parsed after the stop, is not published"
        0 * propertiesChangeHandler.handleChanges("path/to/b", *_)
        !watcher.isWatching()
        watcher.kvHolder.isEmpty()
    }

    void "test that a response of a watch replaced by a restart is not processed by the restarted watcher"() {
        given: 'a watcher whose next query waits, so that the restarted watch stays registered'
        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ofHours(1)
        consulClient.watchValues(*_) >> Mono.never()
        def keyValue = new KeyValue(1234, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value".getBytes()))
        long replaced = ((AtomicLong) watcherField("generation")).get()

        when: 'the watcher is stopped and started again'
        watcher.start()
        watcher.stop()
        watcher.start()
        def live = ((Map) watcherField("listeners")).get("path/to/yaml")

        and: 'the callbacks of the replaced watch run only now, as if they paused before taking the lock'
        callWatcher("onNext", [String, Object, long] as Class[], "path/to/yaml", keyValue, replaced)
        callWatcher("onError", [String, Throwable, long] as Class[], "path/to/yaml", new RuntimeException("late"), replaced)

        then: 'they neither publish nor replace the subscription of the restarted watch'
        live != null
        ((Map) watcherField("listeners")).get("path/to/yaml").is(live)
        0 * propertiesChangeHandler._
    }

    void "test that a response processed while a listener of another path stops the watcher does not set the index of the restarted watch"() {
        given: 'a watcher whose queries wait'
        watcher = new ConfigurationsWatcher(List.of("path/to/yaml"), consulClient, blockingQueriesConfiguration, propertiesChangeHandler, propertySourceReader, watchConfiguration)
        blockingQueriesConfiguration.getDelayDuration() >> Duration.ofHours(1)
        def keyValue = new KeyValue(1234, "path/to/yaml", base64Encoder.encodeToString("foo.bar: value".getBytes()))

        when: 'a response passed the generation check, then a listener of another path stops the watcher'
        watcher.start()
        long generation = ((AtomicLong) watcherField("generation")).get()
        def checkedState = ((java.util.concurrent.atomic.AtomicReference) watcherField("state")).get()
        watcher.stop()

        and: 'the response is processed only now, then the watcher is started again'
        def stateType = Class.forName(AbstractWatcher.name + '$WatchState')
        callWatcher("processNext", [String, Object, long, stateType] as Class[], "path/to/yaml", keyValue, generation, checkedState)
        watcher.start()

        then: 'the first query of the restarted watch does not block on the index read by the stopped watch'
        2 * consulClient.watchValues("path/to/yaml", false, null) >> Mono.never()
        0 * consulClient.watchValues("path/to/yaml", false, 1234)
        watcher.indexedValue("path/to/yaml") == null
    }

    private Object watcherField(String name) {
        def field = AbstractWatcher.getDeclaredField(name)
        field.accessible = true
        field.get(watcher)
    }

    private void callWatcher(String name, Class[] types, Object... args) {
        def method = AbstractWatcher.getDeclaredMethod(name, types)
        method.accessible = true
        method.invoke(watcher, args)
    }
}
