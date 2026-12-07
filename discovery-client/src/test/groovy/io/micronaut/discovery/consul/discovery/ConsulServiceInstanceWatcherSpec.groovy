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
    volatile Closure<Mono<HttpResponse<List<ConsulHealthEntry>>>> respond
    ConsulServiceInstanceWatcher watcher

    def setup() {
        ConsulConfiguration consulConfiguration = new ConsulConfiguration()
        ConsulServiceWatchConfiguration watchConfiguration = new ConsulServiceWatchConfiguration(consulConfiguration)
        watchConfiguration.wait = Duration.ofSeconds(1)
        watchConfiguration.retryDelay = Duration.ofMillis(200)
        watchConfiguration.maxRetryDelay = Duration.ofSeconds(1)
        ConsulServiceWatchClient client = { String service, Boolean passing, List<String> tag, String dc, String filter,
                                            Boolean consistent, Boolean stale, Long queryIndex, String wait ->
            calls.incrementAndGet()
            respond.call()
        } as ConsulServiceWatchClient
        ApplicationEventPublisher<ServiceInstancesChangedEvent> publisher = { event -> events << event } as ApplicationEventPublisher
        watcher = new ConsulServiceInstanceWatcher(client, consulConfiguration, watchConfiguration, publisher, executor)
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

        when:
        sleep(1000)

        then: 'the failing query is retried with a backoff'
        calls.get() <= 5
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

    private List<ServiceInstance> lookup() {
        Flux.from(watcher.getInstances('inventory', { Mono.just(DIRECT) })).blockFirst()
    }

    private Mono<HttpResponse<List<ConsulHealthEntry>>> healthy(Map<String, String> nodeMeta) {
        ConsulCatalogEntry node = new ConsulCatalogEntry('node-1', '10.0.0.1', 'dc1', null, nodeMeta, null)
        ConsulServiceEntry service = new ConsulServiceEntry('inventory', null, 8080, [], 'inventory-1', null)
        Mono.just(HttpResponse.ok([new ConsulHealthEntry(node, service, [])])
            .header(ConsulServiceWatchClient.HEADER_CONSUL_INDEX, String.valueOf(index.incrementAndGet())))
    }
}
