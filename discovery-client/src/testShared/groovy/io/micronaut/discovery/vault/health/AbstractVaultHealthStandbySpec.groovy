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
package io.micronaut.discovery.vault.health

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.health.HealthStatus
import io.micronaut.http.HttpResponse
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.QueryValue
import io.micronaut.management.health.indicator.HealthResult
import io.micronaut.runtime.server.EmbeddedServer
import org.jspecify.annotations.Nullable
import reactor.core.publisher.Mono
import spock.lang.Specification

/**
 * Verifies that DR secondary and performance standby nodes are reported as UP. Vault answers 472 and 473 for them by
 * default, which have no {@link io.micronaut.http.HttpStatus}, so subclasses run with and without the Micronaut
 * Reactor HTTP client, whose result transformer reads the status of error responses.
 */
abstract class AbstractVaultHealthStandbySpec extends Specification {

    static final String SPEC_NAME = 'VaultHealthStandbySpec'
    static final String MODE = 'mock.vault-standby.mode'

    void 'a Vault #mode node is reported as UP'() {
        given:
        EmbeddedServer vault = ApplicationContext.run(EmbeddedServer, ['spec.name': SPEC_NAME, (MODE): mode])
        ApplicationContext context = ApplicationContext.run([
                'vault.client.config.enabled': true,
                'vault.client.uri'           : vault.URL.toString()
        ])

        when:
        HealthResult result = Mono.from(context.getBean(VaultHealthIndicator).result).block()

        then:
        result.status == HealthStatus.UP
        (result.details as Map).state == mode

        cleanup:
        context?.close()
        vault?.close()

        where:
        mode << ['dr-secondary', 'performance-standby']
    }

    void 'a Vault node removed from its cluster is reported as DOWN with its state'() {
        given:
        EmbeddedServer vault = ApplicationContext.run(EmbeddedServer, ['spec.name': SPEC_NAME, (MODE): 'removed-from-cluster'])
        ApplicationContext context = ApplicationContext.run([
                'vault.client.config.enabled': true,
                'vault.client.uri'           : vault.URL.toString()
        ])

        when:
        HealthResult result = Mono.from(context.getBean(VaultHealthIndicator).result).block()

        then:
        result.status == HealthStatus.DOWN
        (result.details as Map).state == 'removed-from-cluster'

        cleanup:
        context?.close()
        vault?.close()
    }

    @Requires(property = 'spec.name', value = SPEC_NAME)
    @Controller('/v1/sys')
    static class StandbyHealthController {

        private final String mode

        StandbyHealthController(@io.micronaut.context.annotation.Value('${' + MODE + '}') String mode) {
            this.mode = mode
        }

        @Get(uri = '/health', produces = MediaType.APPLICATION_JSON)
        HttpResponse<Map<String, Object>> health(@Nullable @QueryValue Integer drsecondarycode,
                                                 @Nullable @QueryValue Integer performancestandbycode,
                                                 @Nullable @QueryValue Integer removedcode) {
            boolean dr = mode == 'dr-secondary'
            // like Vault, 472, 473 and 530 unless the request overrides them
            int status = mode == 'removed-from-cluster' ? (removedcode ?: 530)
                    : dr ? (drsecondarycode ?: 472) : (performancestandbycode ?: 473)
            HttpResponse.<Map<String, Object>>status(status, 'Vault ' + status).body([
                    initialized        : true,
                    sealed             : false,
                    standby            : !dr,
                    performance_standby: !dr,
                    replication_dr_mode: dr ? 'secondary' : 'disabled',
                    version            : '1.17.2'
            ])
        }
    }
}
