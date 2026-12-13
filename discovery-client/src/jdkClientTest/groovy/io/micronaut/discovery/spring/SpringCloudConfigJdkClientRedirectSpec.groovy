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
package io.micronaut.discovery.spring

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.context.env.Environment
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.jdk.JdkHttpClient
import io.micronaut.runtime.server.EmbeddedServer
import org.jspecify.annotations.Nullable
import spock.lang.Specification
import spock.util.environment.RestoreSystemProperties

/**
 * The JDK HTTP client follows redirects itself, without running the client filters again, so the credentials sent
 * to the Spring Cloud Config Server must not be copied to a redirect to another origin.
 */
@RestoreSystemProperties
class SpringCloudConfigJdkClientRedirectSpec extends Specification {

    void setup() {
        System.setProperty(Environment.BOOTSTRAP_CONTEXT_PROPERTY, 'true')
    }

    void 'the JDK client does not send the credentials to another origin the config server redirects to'() {
        given:
        EmbeddedServer otherOrigin = ApplicationContext.run(EmbeddedServer, ['spec.echo': true])
        EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, ['spec.redirect-target': otherOrigin.URL.toString()])

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name'          : 'myapp',
            'micronaut.config-client.enabled'     : true,
            'spring.cloud.config.enabled'         : true,
            'spring.cloud.config.uri'             : configServer.URL.toString(),
            'spring.cloud.config.headers.X-Foo'   : 'foo',
            'spring.cloud.config.token'           : 'vault-token',
            'spring.cloud.config.bearer-token'    : 'oauth-token'
        ])

        then: 'the request is sent by the JDK client'
        context.getBean(HttpClient) instanceof JdkHttpClient

        and: 'the redirected request reaches the other origin without the credentials'
        context.getRequiredProperty('echo.application', String) == 'myapp'
        !context.containsProperty('echo.x-foo')
        !context.containsProperty('echo.x-config-token')
        !context.containsProperty('echo.authorization')

        and: 'the configured server received them'
        configServer.applicationContext.getBean(RedirectingConfigServer).received == [
            'X-Foo': 'foo', 'X-Config-Token': 'vault-token', 'Authorization': 'Bearer oauth-token'
        ]

        cleanup:
        context?.close()
        configServer?.close()
        otherOrigin?.close()
    }

    @Controller('/')
    @Requires(property = 'spec.redirect-target')
    static class RedirectingConfigServer {
        final String target
        volatile Map<String, String> received

        RedirectingConfigServer(@Value('${spec.redirect-target}') String target) {
            this.target = target
        }

        @Get('/{applicationName}{/profiles}')
        HttpResponse<?> readValues(String applicationName, @Nullable String profiles, HttpHeaders headers) {
            received = ['X-Foo', 'X-Config-Token', 'Authorization'].collectEntries { [(it): headers.get(it)] }
            HttpResponse.redirect(URI.create(target.replaceAll('/$', '') + "/$applicationName/$profiles"))
        }
    }

    @Controller('/')
    @Requires(property = 'spec.echo')
    static class EchoConfigServer {

        @Get('/{applicationName}{/profiles}')
        Map<String, Object> readValues(String applicationName, @Nullable String profiles, HttpHeaders headers) {
            Map<String, Object> source = ['echo.application': applicationName]
            ['X-Foo', 'X-Config-Token', 'Authorization'].each { name ->
                String value = headers.get(name)
                if (value != null) {
                    source.put('echo.' + name.toLowerCase(Locale.ROOT), value)
                }
            }
            [
                name           : applicationName,
                profiles       : [profiles],
                propertySources: [[name: 'echo', source: source]]
            ]
        }
    }
}
