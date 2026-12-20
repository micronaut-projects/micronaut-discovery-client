package io.micronaut.discovery.consul.watch

import io.micronaut.context.env.Environment
import io.micronaut.context.env.PropertySource
import io.micronaut.context.event.ApplicationEventPublisher
import io.micronaut.runtime.context.scope.refresh.RefreshEvent
import java.util.concurrent.ExecutorService
import spock.lang.Specification

class PropertiesChangeHandlerSpec extends Specification {

    Environment environment = Mock()
    ApplicationEventPublisher<RefreshEvent> eventPublisher = Mock()
    WatchConfiguration watchConfiguration = Mock()
    ExecutorService blockingExecutor = Mock()

    PropertiesChangeHandler propertiesChangeHandler = new PropertiesChangeHandler(environment, eventPublisher, watchConfiguration, blockingExecutor)

    void "test that Context is updated and RefreshEvent is published"() {
        given:
        def capturedProperties = new ArrayList<PropertySource>()
        final Map<String, Object> previous = new HashMap<>()
        previous.put("key_1", "value_1")
        previous.put("key_2", null)
        previous.put("key_3", "null")
        previous.put("key_4", null)
        previous.put("key_to_delete", "foo")

        final Map<String, Object> next = new HashMap<>()
        next.put("key_1", "value_2")
        next.put("key_2", "null")
        next.put("key_3", null)
        next.put("key_4", null)
        next.put("key_added", "bar")

        final var propertySources = new ArrayList<PropertySource>()
        propertySources.add(PropertySource.of("consul-consul-watcher[test]", previous, 99))
        propertySources.add(PropertySource.of("consul-application", Map.of("key_a", "value_a"), 66))
        1 * environment.getPropertySources() >> propertySources
        1 * watchConfiguration.getImportedPaths() >> Optional.of(List.of('config/application/message'))

        when:
        propertiesChangeHandler.handleChanges("config/consul-watcher,test", previous, next)

        then:
        2 * environment.addPropertySource(_ as PropertySource) >> { arguments ->
            capturedProperties.add(arguments[0])
            return environment
        }
        final var propertySource = capturedProperties
                .stream()
                .filter(ps -> ps.getName() == "consul-consul-watcher[test]")
                .findFirst()
        propertySource.isPresent()
        with(propertySource.get()) { ps ->
            ps.get("key_1") == "value_2"
            ps.get("key_2") == "null"
            ps.get("key_3") == null
            ps.get("key_4") == null
                }

        1 * eventPublisher.publishEvent({
            it instanceof RefreshEvent
            def refreshEvent = it as RefreshEvent
            with(refreshEvent.getSource()) { source ->
                source.size() == 5
            // updated keys, with previous values
                source.get("key_1") == "value_1"
                source.get("key_2") == null
                source.get("key_3") == "null"
            // deleted key, with previous value
                source.get("key_to_delete") == "foo"
            // added key, with null value ?
                source.get("key_added") == null
            }
        })
    }

    void "test that nothing is done when no differences found"() {
        given:
        final Map<String, Object> previous = Map.of("key_1", "value_1")
        final Map<String, Object> next = Map.of("key_1", "value_1")
        0 * watchConfiguration._

        when:
        propertiesChangeHandler.handleChanges("config/consul-watcher", previous, next)

        then:
        0 * environment._
        0 * eventPublisher._
    }

    void "test that keep going when type classes are different but numbers"() {
        given:
        final Map<String, Object> previous = Map.of("key_int", 1)
        final Map<String, Object> next = Map.of("key_int", 1.0)

        final var propertySources = new ArrayList<PropertySource>()
        propertySources.add(PropertySource.of("consul-application", Map.of("key_int", 1), 66))
        1 * environment.getPropertySources() >> propertySources
        1 * watchConfiguration.getImportedPaths() >> Optional.empty()

        when:
        propertiesChangeHandler.handleChanges("config/application", previous, next)

        then:
        1 * environment.addPropertySource({ it.get("key_int").toString() == "1.0" })
        1 * eventPublisher.publishEvent({
            it instanceof RefreshEvent
            def refreshEvent = it as RefreshEvent
            refreshEvent.getSource().get("key_int").toString() == "1"
        })
    }

    void "test that importer watch metadata maps kv path back to imported property source"() {
        given:
        def capturedProperties = new ArrayList<PropertySource>()
        final Map<String, Object> previous = Map.of("message", "hello")
        final Map<String, Object> next = Map.of("message", "goodbye")
        1 * watchConfiguration.getImportedPaths() >> Optional.empty()

        final var imported = PropertySource.of("consul://localhost:8500/config/application?watch=true", [message: 'hello'], 100)
        final var propertySources = new ArrayList<PropertySource>()
        propertySources.add(imported)
        1 * environment.getPropertySources() >> propertySources

        when:
        propertiesChangeHandler.handleChanges('config/application/message', previous, next)

        then:
        1 * environment.addPropertySource(_ as PropertySource) >> { arguments ->
            capturedProperties.add(arguments[0])
            return environment
        }
        capturedProperties[0].getName() == 'consul://localhost:8500/config/application?watch=true'
        capturedProperties[0].get('message') == 'hello'
        1 * eventPublisher.publishEvent({
            it instanceof RefreshEvent
            (it as RefreshEvent).source.get('message') == 'hello'
        })
    }

    void "test that a value changed during an outage of a watched import is applied through the importer refresh"() {
        given: "the property source of a watched import is named after its declaration"
        watchConfiguration.getImportedPaths() >> Optional.of(List.of('config/application'))
        Runnable refresh = null

        when: "the first value read after the outage is reconciled"
        def loaded = propertiesChangeHandler.reconcile('config/application', [message: 'changed during the outage'], {} as Runnable)

        then: "the import is read again and the differences are published"
        loaded
        1 * blockingExecutor.execute(_ as Runnable) >> { arguments -> refresh = arguments[0] }
        0 * environment.addPropertySource(_)

        when:
        refresh.run()

        then:
        1 * environment.refreshAndDiff() >> [message: 'loaded at startup']
        1 * eventPublisher.publishEvent({ (it as RefreshEvent).source == [message: 'loaded at startup'] })
    }

    void "test that a value changed during an outage is applied to the property source loaded at startup"() {
        given:
        watchConfiguration.getImportedPaths() >> Optional.empty()
        def capturedProperties = new ArrayList<PropertySource>()
        environment.getPropertySources() >> [PropertySource.of("consul-application", [message: 'loaded at startup'], 66)]

        when:
        def loaded = propertiesChangeHandler.reconcile('config/application', [message: 'changed during the outage'], {} as Runnable)

        then:
        loaded
        1 * environment.addPropertySource(_ as PropertySource) >> { arguments ->
            capturedProperties.add(arguments[0])
            return environment
        }
        capturedProperties[0].name == 'consul-application'
        capturedProperties[0].get('message') == 'changed during the outage'
        1 * eventPublisher.publishEvent({ (it as RefreshEvent).source == [message: 'loaded at startup'] })
    }

    void "test that nothing is reconciled when no configuration was loaded at startup"() {
        given:
        watchConfiguration.getImportedPaths() >> Optional.empty()
        environment.getPropertySources() >> [PropertySource.of("consul-other", [message: 'other'], 66)]

        when:
        def loaded = propertiesChangeHandler.reconcile('config/application', [message: 'created later'], {} as Runnable)

        then:
        !loaded
        0 * eventPublisher._
        0 * environment.addPropertySource(_)
    }

    void "test that a failed refresh of a watched import is reported"() {
        given:
        watchConfiguration.getImportedPaths() >> Optional.of(List.of('config/application'))
        Runnable refresh = null
        def failures = 0

        when:
        propertiesChangeHandler.reconcile('config/application', [message: 'changed during the outage'], { failures++ } as Runnable)

        then:
        1 * blockingExecutor.execute(_ as Runnable) >> { arguments -> refresh = arguments[0] }

        when:
        refresh.run()

        then: "the failure is reported so the refresh is attempted again"
        1 * environment.refreshAndDiff() >> { throw new IllegalStateException("Connection refused") }
        0 * eventPublisher._
        failures == 1
    }

    void "test that a refresh rejected by the executor is reported and the next refresh of the same value applies it"() {
        given:
        watchConfiguration.getImportedPaths() >> Optional.of(List.of('config/application'))
        environment.getPropertySources() >> []
        def failures = 0
        Runnable refresh = null

        when: "the refresh of a changed import cannot be queued"
        propertiesChangeHandler.handleChanges('config/application', [message: 'old'], [message: 'new'], { failures++ } as Runnable)

        then: "the failure is reported so the refresh is attempted again"
        1 * blockingExecutor.execute(_ as Runnable) >> { throw new java.util.concurrent.RejectedExecutionException("shutting down") }
        0 * environment.refreshAndDiff()
        failures == 1

        when: "the same value is read again and reconciled"
        propertiesChangeHandler.reconcile('config/application', [message: 'new'], { failures++ } as Runnable)
        refresh.run()

        then: "the imported configuration is refreshed"
        1 * blockingExecutor.execute(_ as Runnable) >> { arguments -> refresh = arguments[0] }
        1 * environment.refreshAndDiff() >> [message: 'old']
        1 * eventPublisher.publishEvent({ RefreshEvent event -> event.source == [message: 'old'] })
        failures == 1
    }

    void "test that the imported configuration is not refreshed once the watcher is stopped"() {
        given:
        watchConfiguration.getImportedPaths() >> Optional.of(List.of('config/application'))
        propertiesChangeHandler.setRefreshScope({ Runnable task -> { -> } as Runnable } as PropertiesChangeHandler.RefreshScope)
        Runnable refresh = null
        def failures = 0

        when:
        propertiesChangeHandler.reconcile('config/application', [message: 'changed during the outage'], { failures++ } as Runnable)

        then:
        1 * blockingExecutor.execute(_ as Runnable) >> { arguments -> refresh = arguments[0] }

        when: "the watcher has been stopped before the queued refresh runs"
        refresh.run()

        then:
        0 * environment.refreshAndDiff()
        0 * eventPublisher._
        failures == 0
    }
}
