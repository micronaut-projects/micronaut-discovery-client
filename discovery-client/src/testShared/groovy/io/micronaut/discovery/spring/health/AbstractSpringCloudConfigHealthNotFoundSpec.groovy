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
package io.micronaut.discovery.spring.health

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.health.HealthStatus
import io.micronaut.http.HttpResponse
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.management.health.indicator.HealthResult
import io.micronaut.runtime.server.EmbeddedServer
import reactor.core.publisher.Mono
import spock.lang.Specification

/**
 * Verifies that a config server answering 404, for example for an unknown label, is reported as DOWN while an
 * environment without property sources is reported as UP. The Micronaut Reactor HTTP client turns a 404 response into
 * an empty result, so subclasses run with and without it.
 */
abstract class AbstractSpringCloudConfigHealthNotFoundSpec extends Specification {

    static final String SPEC_NAME = 'SpringCloudConfigHealthNotFoundSpec'

    void 'a config server answering 404 for the label is reported as DOWN'() {
        when:
        HealthResult result = check('missing-label')

        then:
        result.status == HealthStatus.DOWN
    }

    void 'an environment without property sources is reported as UP'() {
        when:
        HealthResult result = check('empty-label')

        then:
        result.status == HealthStatus.UP
        (result.details as Map)['property-sources'] == []
    }

    private static HealthResult check(String label) {
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, ['spec.name': SPEC_NAME])
        ApplicationContext context = ApplicationContext.run([
                'micronaut.application.name'            : 'myapp',
                'spring.cloud.config.enabled'           : true,
                'spring.cloud.config.uri'               : configServer.URL.toString(),
                'spring.cloud.config.label'             : label,
                'spring.cloud.config.config.retry-count': 1,
                'spring.cloud.config.config.retry-delay': '10ms'
        ])
        try {
            return Mono.from(context.getBean(SpringCloudConfigHealthIndicator).result).block()
        } finally {
            context.close()
            configServer.close()
        }
    }

    @Requires(property = 'spec.name', value = SPEC_NAME)
    @Controller
    static class LabelConfigServerController {

        @Get(uri = '/{application}/{profiles}/{label}', produces = MediaType.APPLICATION_JSON)
        HttpResponse<?> environment(String application, String profiles, String label) {
            if (label != 'empty-label') {
                return HttpResponse.notFound()
            }
            HttpResponse.ok([name: application, profiles: profiles.split(','), label: label, propertySources: []])
        }
    }
}
