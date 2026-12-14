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
package io.micronaut.discovery.consul.discovery

import io.micronaut.context.event.ApplicationEventPublisher
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.consul.ConsulConfiguration
import io.micronaut.discovery.consul.client.v1.ConsulCatalogEntry
import io.micronaut.discovery.consul.client.v1.ConsulHealthEntry
import io.micronaut.discovery.consul.client.v1.ConsulServiceEntry
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import org.reactivestreams.Publisher
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies how the Consul service instance watch handles the responses of its blocking queries.
 */
class ConsulServiceInstanceWatcherSpec extends Specification {

    static final List<ServiceInstance> DIRECT = [ServiceInstance.of('inventory', 'direct', 1)]

    PollingConditions conditions = new PollingConditions(timeout: 10, delay: 0.05)
    ExecutorService executor = Executors.newSingleThreadExecutor()
    List<ServiceInstancesChangedEvent> events = new CopyOnWriteArrayList<>()
    AtomicInteger calls = new AtomicInteger()
    AtomicLong index = new AtomicLong(1)
    List<String> waits = new CopyOnWriteArrayList<>()
    volatile Closure<Mono<HttpResponse<List<ConsulHealthEntry>>>> respond
    ConsulServiceInstanceWatcher watcher

    def setup() {
        watcher = createWatcher(null)
    }

    private ConsulServiceInstanceWatcher createWatcher(Duration idleTimeout, Duration retryDelay = Duration.ofMillis(200),
                                                   Duration blockingWait = Duration.ofSeconds(1)) {
        ConsulConfiguration consulConfiguration = new ConsulConfiguration()
        ConsulServiceWatchConfiguration watchConfiguration = new ConsulServiceWatchConfiguration(consulConfiguration)
        watchConfiguration.idleTimeout = idleTimeout
        watchConfiguration.wait = blockingWait
        watchConfiguration.retryDelay = retryDelay
        watchConfiguration.maxRetryDelay = Duration.ofSeconds(1)
        ConsulServiceWatchClient client = { String service, Boolean passing, List<String> tag, String dc, String filter,
                                            Boolean consistent, Boolean stale, Long queryIndex, String wait ->
            calls.incrementAndGet()
            if (wait != null) {
                waits << wait
            }
            respond.call()
        } as ConsulServiceWatchClient
        ApplicationEventPublisher<ServiceInstancesChangedEvent> publisher = { event -> events << event } as ApplicationEventPublisher
        new ConsulServiceInstanceWatcher(client, consulConfiguration, watchConfiguration, publisher, executor)
    }

    def cleanup() {
        watcher.close()
        executor.shutdownNow()
    }

    void 'a cold watch whose query completes empty falls back to direct queries and retries with a backoff'() {
        given: 'the Reactor HTTP client completes empty on a 404'
        respond = { Mono.empty() }

        when:
        long start = System.nanoTime()
        List<ServiceInstance> instances = lookup()
        long elapsedMillis = (System.nanoTime() - start).intdiv(1_000_000)

        then: 'the lookup queries Consul directly without waiting for the initial query timeout'
        instances == DIRECT
        elapsedMillis < 2000
        !watcher.isWatching('inventory')

        and: 'the failing query is retried'
        conditions.eventually {
            assert calls.get() >= 2
        }

        when:
        sleep(1000)

        then: 'with a backoff rather than in a tight loop'
        calls.get() <= 5
    }

    void 'the retry delay doubles for each failure until it reaches the maximum'() {
        expect:
        ConsulServiceInstanceWatcher.retryDelay(retry, max, errors) == expected

        where:
        retry                   | max                    | errors || expected
        Duration.ofMillis(200)  | Duration.ofSeconds(1)  | 1      || Duration.ofMillis(200)
        Duration.ofMillis(200)  | Duration.ofSeconds(1)  | 3      || Duration.ofMillis(800)
        Duration.ofMillis(200)  | Duration.ofSeconds(1)  | 4      || Duration.ofSeconds(1)
        Duration.ofNanos(1000)  | Duration.ofSeconds(30) | 21     || Duration.ofNanos(1000L << 20)
        Duration.ofNanos(1000)  | Duration.ofSeconds(30) | 25     || Duration.ofNanos(1000L << 24)
        Duration.ofNanos(1000)  | Duration.ofSeconds(30) | 26     || Duration.ofSeconds(30)
        Duration.ofNanos(1000)  | Duration.ofSeconds(30) | 1000   || Duration.ofSeconds(30)
        Duration.ofNanos(500)   | Duration.ofSeconds(1)  | 2      || Duration.ofNanos(1000)
        Duration.ZERO           | Duration.ofSeconds(1)  | 1000   || Duration.ZERO
    }

    void 'a retry delay below a millisecond still backs off'() {
        given: 'a retry delay of half a millisecond'
        watcher.close()
        watcher = createWatcher(null, Duration.parse('PT0.0005S'))
        respond = { Mono.empty() }

        when: 'the watch keeps failing for a second'
        lookup()
        sleep(1000)

        then: 'the delay doubles from half a millisecond up to the maximum, rather than retrying at once'
        calls.get() <= 30
    }

    void 'a warm watch whose query completes empty stops serving its snapshot'() {
        given:
        respond = { healthy(['zone': 'a']) }

        expect:
        lookup()*.host == ['10.0.0.1']
        conditions.eventually {
            assert watcher.isWatching('inventory')
        }

        when:
        respond = { Mono.empty() }

        then:
        conditions.eventually {
            assert !watcher.isWatching('inventory')
        }
        lookup() == DIRECT
        events.isEmpty()
    }

    void 'an error status does not replace the snapshot when error statuses do not throw'() {
        given:
        respond = { healthy(['zone': 'a']) }

        expect:
        lookup()*.host == ['10.0.0.1']
        conditions.eventually {
            assert watcher.isWatching('inventory')
        }

        when: 'Consul answers 503 without a body'
        respond = { Mono.just(HttpResponse.status(HttpStatus.SERVICE_UNAVAILABLE).header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, '99')) }

        then: 'the watch fails instead of announcing that every instance disappeared'
        conditions.eventually {
            assert !watcher.isWatching('inventory')
        }
        events.isEmpty()
        lookup() == DIRECT
    }

    void 'a change of the node metadata publishes an event'() {
        given:
        respond = { healthy(['zone': 'a']) }

        expect:
        lookup()*.metadata*.get('zone', String).collect { it.orElse(null) } == ['a']
        conditions.eventually {
            assert calls.get() > 2
        }
        events.isEmpty()

        when: 'only the metadata of the node changes'
        respond = { healthy(['zone': 'b']) }

        then:
        conditions.eventually {
            assert events.size() == 1
        }
        events[0].previousInstances*.metadata*.get('zone', String).collect { it.orElse(null) } == ['a']
        events[0].instances*.metadata*.get('zone', String).collect { it.orElse(null) } == ['b']
        lookup()*.metadata*.get('zone', String).collect { it.orElse(null) } == ['b']
    }

    void 'a lookup subscribed to after the watch failed queries Consul directly'() {
        given: 'a lookup, whose first subscription starts the watch'
        respond = { healthy(['zone': 'a']) }
        def pending = watcher.getInstances('inventory', { Mono.just(DIRECT) })
        assert Flux.from(pending).blockFirst()*.host == ['10.0.0.1']

        when: 'a later query fails'
        conditions.eventually {
            assert watcher.isWatching('inventory')
        }
        respond = { Mono.error(new IOException('Connection refused')) }
        conditions.eventually {
            assert !watcher.isWatching('inventory')
        }

        then: 'the lookup subscribed to again does not serve the snapshot of the failed watch'
        Flux.from(pending).blockFirst() == DIRECT
    }

    void 'a warm watch answered without a body fails instead of announcing that every instance disappeared'() {
        given:
        respond = { healthy(['zone': 'a']) }

        expect:
        lookup()*.host == ['10.0.0.1']
        conditions.eventually {
            assert watcher.isWatching('inventory')
        }

        when: 'Consul answers 200 without a body'
        respond = { Mono.just(HttpResponse.<List<ConsulHealthEntry>>ok().header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, String.valueOf(index.incrementAndGet()))) }

        then:
        conditions.eventually {
            assert !watcher.isWatching('inventory')
        }
        events.isEmpty()
        lookup() == DIRECT
    }

    void 'a warm watch answered with an empty list clears its snapshot'() {
        given:
        respond = { healthy(['zone': 'a']) }

        expect:
        lookup()*.host == ['10.0.0.1']
        conditions.eventually {
            assert watcher.isWatching('inventory')
        }

        when: 'every instance is deregistered'
        respond = { Mono.just(HttpResponse.ok([]).header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, String.valueOf(index.incrementAndGet()))) }

        then:
        conditions.eventually {
            assert events.size() == 1
        }
        events[0].instances.isEmpty()
        watcher.isWatching('inventory')
        lookup().isEmpty()
    }

    void 'a lookup subscribed to after the idle eviction of its watch does not serve the evicted snapshot'() {
        given:
        watcher.close()
        watcher = createWatcher(Duration.ofMillis(300))
        respond = { healthy(['zone': 'a']) }
        Publisher<List<ServiceInstance>> lookup = watcher.getInstances('inventory', { Mono.just(DIRECT) })

        expect:
        Flux.from(lookup).blockFirst()*.host == ['10.0.0.1']

        when: 'the watch is evicted, then every instance is deregistered'
        conditions.eventually {
            assert !watcher.watchedServiceIds.contains('inventory')
        }
        respond = { Mono.just(HttpResponse.ok([]).header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, String.valueOf(index.incrementAndGet()))) }

        then: 'subscribing to the same lookup again reads the current instances'
        Flux.from(lookup).blockFirst().isEmpty()
    }

    void 'a change of a node metadata key the service overrides publishes no event'() {
        given:
        respond = { healthy(['zone': 'a', 'rack': 'r1'], ['zone': 'service-zone']) }

        expect:
        lookup()*.metadata*.get('zone', String).collect { it.orElse(null) } == ['service-zone']
        conditions.eventually {
            assert calls.get() > 2
        }

        when: 'only the overridden key changes on the node'
        respond = { healthy(['zone': 'b', 'rack': 'r1'], ['zone': 'service-zone']) }
        int before = calls.get()
        conditions.eventually {
            assert calls.get() > before + 2
        }

        then:
        events.isEmpty()

        when: 'a key the service does not override changes'
        respond = { healthy(['zone': 'b', 'rack': 'r2'], ['zone': 'service-zone']) }

        then:
        conditions.eventually {
            assert events.size() == 1
        }
    }

    void 'the request timeout of the Consul client is raised to cover the blocking query wait'() {
        given:
        ConsulConfiguration consulConfiguration = new ConsulConfiguration()
        consulConfiguration.requestTimeout = requestTimeout
        ConsulServiceWatchConfiguration watchConfiguration = new ConsulServiceWatchConfiguration(consulConfiguration)

        expect:
        watchConfiguration.requestTimeout == expected

        where:
        requestTimeout          | expected
        null                    | null
        Duration.ofSeconds(5)   | Duration.ofSeconds(55).plus(Duration.ofSeconds(55).dividedBy(16)).plusSeconds(6)
        Duration.ofMinutes(10)  | Duration.ofMinutes(10)
    }

    void 'a blocking query wait shorter than a millisecond is raised to one millisecond'() {
        given:
        ConsulServiceWatchConfiguration watchConfiguration = new ConsulServiceWatchConfiguration(new ConsulConfiguration())

        when:
        watchConfiguration.wait = wait

        then:
        watchConfiguration.wait == expected

        where:
        wait                        | expected
        Duration.ofNanos(1)         | Duration.ofMillis(1)
        Duration.ofNanos(500_000)   | Duration.ofMillis(1)
        Duration.ofMillis(1)        | Duration.ofMillis(1)
        Duration.ofNanos(1_500_000) | Duration.ofNanos(1_500_000)
        Duration.ZERO               | ConsulServiceWatchConfiguration.DEFAULT_WAIT
        Duration.ofMillis(-1)       | ConsulServiceWatchConfiguration.DEFAULT_WAIT
        null                        | ConsulServiceWatchConfiguration.DEFAULT_WAIT
    }

    void 'a sub-millisecond blocking query wait is sent as one millisecond'() {
        given:
        watcher.close()
        watcher = createWatcher(null, Duration.ofMillis(200), Duration.ofNanos(500_000))
        respond = { healthy([:]) }

        when:
        lookup()

        then: 'the queries after the first carry an index and the wait'
        conditions.eventually {
            assert !waits.isEmpty()
        }
        waits.every { it == '1ms' }
    }

    private List<ServiceInstance> lookup() {
        Flux.from(watcher.getInstances('inventory', { Mono.just(DIRECT) })).blockFirst()
    }

    private Mono<HttpResponse<List<ConsulHealthEntry>>> healthy(Map<String, String> nodeMeta, Map<String, String> serviceMeta = null) {
        ConsulCatalogEntry node = new ConsulCatalogEntry('node-1', '10.0.0.1', 'dc1', null, nodeMeta, null)
        ConsulServiceEntry service = new ConsulServiceEntry('inventory', null, 8080, [], 'inventory-1', serviceMeta)
        Mono.just(HttpResponse.ok([new ConsulHealthEntry(node, service, [])])
            .header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, String.valueOf(index.incrementAndGet())))
    }
}
