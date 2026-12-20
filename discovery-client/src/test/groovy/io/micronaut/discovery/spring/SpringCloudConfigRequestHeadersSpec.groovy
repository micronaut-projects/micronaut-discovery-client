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
import io.micronaut.context.env.Environment
import io.micronaut.context.env.PropertySource
import io.micronaut.context.env.ConfigImportPropertySourcesLocator
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.context.annotation.Requires
import io.micronaut.context.annotation.Value
import io.micronaut.discovery.spring.config.SpringCloudClientConfiguration
import io.micronaut.discovery.spring.config.client.SpringCloudConfigClient
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import org.jspecify.annotations.Nullable
import reactor.core.publisher.Mono
import io.micronaut.runtime.server.EmbeddedServer
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.environment.RestoreSystemProperties

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Verifies custom headers, the {@code X-Config-Token} header and bearer authorization
 * are sent to the Spring Cloud Config Server by both the legacy client and the {@code springcloud://} importer.
 */
@RestoreSystemProperties
class SpringCloudConfigRequestHeadersSpec extends Specification {

    @TempDir
    Path tempDir

    private static final String BASIC_USER_SECURED = 'Basic ' + Base64.encoder.encodeToString('user:secured'.getBytes(StandardCharsets.UTF_8))

    @Shared
    @AutoCleanup
    EmbeddedServer configServer = ApplicationContext.run(EmbeddedServer, [(MockSpringCloudConfigHeaderEchoServer.ENABLED): true])

    void setup() {
        System.setProperty(Environment.BOOTSTRAP_CONTEXT_PROPERTY, 'true')
    }

    void 'legacy client sends configured headers, config token and bearer token'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.headers.X-Foo': 'foo',
            'spring.cloud.config.headers.X-Bar': 'bar',
            'spring.cloud.config.token': 'vault-token',
            'spring.cloud.config.bearer-token': 'oauth-token'
        ]))

        then:
        context.getRequiredProperty('echo.application', String) == 'myapp'
        context.getRequiredProperty('echo.x-foo', String) == 'foo'
        context.getRequiredProperty('echo.x-bar', String) == 'bar'
        context.getRequiredProperty('echo.x-config-token', String) == 'vault-token'
        context.getRequiredProperty('echo.authorization', String) == 'Bearer oauth-token'

        cleanup:
        context?.close()
    }

    void 'legacy client sends configured headers together with basic authorization'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.label': 'main',
            'spring.cloud.config.headers.X-Foo': 'foo',
            'spring.cloud.config.username': 'user',
            'spring.cloud.config.password': 'secured'
        ]))

        then:
        context.getRequiredProperty('echo.x-foo', String) == 'foo'
        context.getRequiredProperty('echo.authorization', String) == BASIC_USER_SECURED
        !context.containsProperty('echo.x-config-token')

        cleanup:
        context?.close()
    }

    void 'legacy client sends an authorization header configured through headers'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.headers.Authorization': 'Custom abc'
        ]))

        then:
        context.getRequiredProperty('echo.authorization', String) == 'Custom abc'

        cleanup:
        context?.close()
    }

    void 'legacy client rejects ambiguous authorization configuration: #description'() {
        when:
        ApplicationContext.run(legacyConfig(config))

        then:
        ConfigurationException e = thrown()
        e.message.contains('Only one of')
        e.message.contains('spring.cloud.config.bearer-token')

        where:
        description                       | config
        'basic auth and bearer token'     | ['spring.cloud.config.username': 'user', 'spring.cloud.config.password': 'secured', 'spring.cloud.config.bearer-token': 'oauth-token']
        'basic auth and header'           | ['spring.cloud.config.username': 'user', 'spring.cloud.config.password': 'secured', 'spring.cloud.config.headers.Authorization': 'Bearer x']
        'bearer token and header'         | ['spring.cloud.config.bearer-token': 'oauth-token', 'spring.cloud.config.headers.authorization': 'Bearer x']
    }

    void 'springcloud importer sends the headers, config token and bearer token of the application configuration'() {
        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'            : "springcloud://localhost:${configServer.port}/myapp/default",
            'spring.cloud.config.token'          : 'vault-token',
            'spring.cloud.config.bearer-token'   : 'oauth-token',
            'spring.cloud.config.headers.X-Foo'  : 'foo',
            'spring.cloud.config.headers.X-Bar'  : 'bar'
        ])

        then:
        context.getRequiredProperty('echo.application', String) == 'myapp'
        context.getRequiredProperty('echo.x-foo', String) == 'foo'
        context.getRequiredProperty('echo.x-bar', String) == 'bar'
        context.getRequiredProperty('echo.x-config-token', String) == 'vault-token'
        context.getRequiredProperty('echo.authorization', String) == 'Bearer oauth-token'

        cleanup:
        context?.close()
    }

    void 'springcloud importer sends headers together with user-info basic authorization'() {
        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'          : "springcloud://user:secured@localhost:${configServer.port}/myapp/default?label=main",
            'spring.cloud.config.headers.X-Foo': 'foo'
        ])

        then:
        context.getRequiredProperty('echo.x-foo', String) == 'foo'
        context.getRequiredProperty('echo.authorization', String) == BASIC_USER_SECURED

        cleanup:
        context?.close()
    }

    void 'springcloud importer sends the headers and tokens of the application configuration with a structured import declaration'() {
        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [[
                provider    : 'springcloud',
                uri         : configServer.URL.toString(),
                application : 'myapp',
                profiles    : 'default'
            ]],
            'spring.cloud.config.token'        : 'vault-token',
            'spring.cloud.config.bearer-token' : 'oauth-token',
            'spring.cloud.config.headers.X-Foo': 'foo'
        ])

        then:
        context.getRequiredProperty('echo.x-foo', String) == 'foo'
        context.getRequiredProperty('echo.x-config-token', String) == 'vault-token'
        context.getRequiredProperty('echo.authorization', String) == 'Bearer oauth-token'

        cleanup:
        context?.close()
    }

    void 'springcloud importer rejects basic authorization combined with a bearer token'() {
        when:
        ApplicationContext.run([
            'micronaut.config.import'         : "springcloud://user:secured@localhost:${configServer.port}/myapp/default",
            'spring.cloud.config.bearer-token': 'oauth-token'
        ])

        then:
        ConfigurationException e = thrown()
        e.message.contains('Only one of')
    }

    void 'legacy client sends header names containing dots as configured'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.headers.X.Tenant': 'acme'
        ]))

        then:
        context.getBean(SpringCloudClientConfiguration).headers == ['X.Tenant': 'acme']
        context.getRequiredProperty('echo.x.tenant', String) == 'acme'

        cleanup:
        context?.close()
    }

    void 'springcloud import declarations reject tokens and headers without showing them'() {
        when:
        ApplicationContext.run(declaration)

        then:
        ConfigurationException e = thrown()
        e.message.contains(property)
        !e.message.contains('s3cr3t-value')

        where:
        declaration                                                                                                            | property
        ['micronaut.config.import': "springcloud://localhost:${configServer.port}/myapp/default?token=s3cr3t-value".toString()]        | 'spring.cloud.config.token'
        ['micronaut.config.import': "springcloud://localhost:${configServer.port}/myapp/default?bearer-token=s3cr3t-value".toString()] | 'spring.cloud.config.bearer-token'
        ['micronaut.config.import': "springcloud://localhost:${configServer.port}/myapp/default?header.X-Foo=s3cr3t-value".toString()] | 'spring.cloud.config.headers.X-Foo'
        indexed('token')                                                                                                       | 'spring.cloud.config.token'
        indexed('headers.X-Tenant')                                                                                            | 'spring.cloud.config.headers.X-Tenant'
    }

    void 'the property source registered for a springcloud import is named without the tokens and headers'() {
        when: 'the tokens and a header are configured as properties of the application'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'          : "springcloud://localhost:${configServer.port}/myapp/default?label=main".toString(),
            'spring.cloud.config.token'        : 'vault-s3cr3t',
            'spring.cloud.config.headers.X-Foo': 'header-s3cr3t'
        ])
        // the imported sources as Core names them and adds them to the environment, which does not list them
        PropertySource source = new ConfigImportPropertySourcesLocator().load(context.environment).find { it.get('echo.application') != null }

        then: 'the source Core registers names neither of them'
        context.getRequiredProperty('echo.x-config-token', String) == 'vault-s3cr3t'
        context.getRequiredProperty('echo.x-foo', String) == 'header-s3cr3t'
        source != null
        source.name.startsWith("springcloud://localhost:${configServer.port}/myapp/default")
        source.origin.location() == source.name
        [source.name, source.origin.location()].every { String value -> !value.contains('vault-s3cr3t') && !value.contains('header-s3cr3t') }

        cleanup:
        context?.close()
    }

    void 'a structured springcloud import sends the headers of a file imported between it and another structured springcloud import'() {
        given: 'a file with a request header'
        Path headers = tempDir.resolve('config-server-between.properties')
        Files.writeString(headers, 'spring.cloud.config.headers.X-Foo=from-file\n')
        MockSpringCloudConfigHeaderEchoServer echo = configServer.applicationContext.getBean(MockSpringCloudConfigHeaderEchoServer)
        echo.requests.clear()

        when: 'an import, the file and an import of another application are declared in that order'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                [provider: 'springcloud', uri: configServer.URL.toString(), application: 'first', profiles: 'default'],
                "file://${headers.toAbsolutePath()}".toString(),
                [provider: 'springcloud', uri: configServer.URL.toString(), application: 'second', profiles: 'default']
            ]
        ])

        then: 'only the import declared after the file sends its header, whenever the imports are loaded'
        echo.requests.unique(false) == [['first', null], ['second', 'from-file']]

        cleanup:
        context?.close()
    }

    void 'springcloud importer does not send the bearer token of a file imported after it'() {
        given: 'a file with a bearer token'
        Path credentials = tempDir.resolve('config-server-after.properties')
        Files.writeString(credentials, 'spring.cloud.config.bearer-token=late-oauth-token\n')

        when: 'the application imports the Config Server and then the file'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "springcloud://localhost:${configServer.port}/myapp/default".toString(),
                "file://${credentials.toAbsolutePath()}".toString()
            ]
        ])

        then: 'the request that loads the configuration carries no authorization'
        context.getRequiredProperty('echo.application', String) == 'myapp'
        !context.containsProperty('echo.authorization')

        cleanup:
        context?.close()
    }

    void 'springcloud importer gives the bearer token of a file imported by two property sources the higher precedence'() {
        given: 'a file with a bearer token'
        Path credentials = tempDir.resolve('config-server-shared.properties')
        Files.writeString(credentials, 'spring.cloud.config.bearer-token=file-oauth-token\n')
        String file = "file://${credentials.toAbsolutePath()}".toString()

        when: 'a source imports the file, a source above it sets another token, and the highest imports the file and the Config Server'
        ApplicationContext context = ApplicationContext.builder()
            .propertySources(
                PropertySource.of('low', ['micronaut.config.import': [file]], 100),
                PropertySource.of('intermediate', ['spring.cloud.config.bearer-token': 'intermediate-token'], 200),
                PropertySource.of('high', ['micronaut.config.import': [file,
                    "springcloud://localhost:${configServer.port}/myapp/default".toString()]], 300))
            .start()

        then: 'the token of the file imported by the highest source overrides the intermediate one'
        context.getRequiredProperty('echo.authorization', String) == 'Bearer file-oauth-token'

        cleanup:
        context?.close()
    }

    void 'springcloud importer sends the bearer token of a file imported before it with the first request'() {
        given: 'a file with the bearer token'
        Path credentials = tempDir.resolve('config-server.properties')
        Files.writeString(credentials, 'spring.cloud.config.bearer-token=file-oauth-token\n')

        when: 'the application imports the file and then the Config Server'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "file://${credentials.toAbsolutePath()}".toString(),
                "springcloud://localhost:${configServer.port}/myapp/default".toString()
            ]
        ])

        then: 'the request that loads the configuration carries the token'
        context.getRequiredProperty('echo.authorization', String) == 'Bearer file-oauth-token'

        cleanup:
        context?.close()
    }

    void 'the property source registered for a structured springcloud import with Basic credentials is named without them'() {
        when: 'the Basic credentials are configured as properties of the application'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'     : [[
                provider   : 'springcloud',
                uri        : configServer.URL.toString(),
                application: 'myapp',
                profiles   : 'default'
            ]],
            'spring.cloud.config.username': 'user',
            'spring.cloud.config.password': 'secured'
        ])
        // the imported sources as Core names them and adds them to the environment, which does not list them
        PropertySource source = new ConfigImportPropertySourcesLocator().load(context.environment).find { it.get('echo.application') != null }

        then: 'the request is authenticated and the source Core registers names neither credential'
        context.getRequiredProperty('echo.authorization', String) == BASIC_USER_SECURED
        source != null
        source.origin.location() == source.name
        [source.name, source.origin.location()].every { String value -> !value.contains('secured') }

        cleanup:
        context?.close()
    }

    private Map<String, Object> indexed(String option) {
        [
            'micronaut.config.import[0].provider'   : 'springcloud',
            'micronaut.config.import[0].uri'        : configServer.URL.toString(),
            'micronaut.config.import[0].application': 'myapp',
            'micronaut.config.import[0].profiles'   : 'default',
            ("micronaut.config.import[0].${option}".toString()): 's3cr3t-value'
        ]
    }

    void 'a direct client call rejects ambiguous authorization configuration'() {
        given:
        System.setProperty(Environment.BOOTSTRAP_CONTEXT_PROPERTY, 'false')
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'micronaut.config-client.enabled'   : false,
            'spring.cloud.config.username'      : 'user',
            'spring.cloud.config.password'      : 'secured',
            'spring.cloud.config.bearer-token'  : 'oauth-token'
        ]))
        SpringCloudConfigClient client = context.getBean(SpringCloudConfigClient)

        when:
        Mono.from(client.readValues('myapp', 'default')).block()

        then:
        ConfigurationException e = thrown()
        e.message.contains('Only one of')

        cleanup:
        context?.close()
    }

    void 'credentials are not sent to another origin the config server redirects to'() {
        given:
        EmbeddedServer redirectingServer = ApplicationContext.run(EmbeddedServer, [
            'spec.redirect-target': configServer.URL.toString()
        ])

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.uri'          : redirectingServer.URL.toString(),
            'spring.cloud.config.headers.X-Foo': 'foo',
            'spring.cloud.config.token'        : 'vault-token',
            'spring.cloud.config.bearer-token' : 'oauth-token'
        ]))

        then: 'the redirected request reaches the other origin without the credentials'
        context.getRequiredProperty('echo.application', String) == 'myapp'
        !context.containsProperty('echo.x-foo')
        !context.containsProperty('echo.x-config-token')
        !context.containsProperty('echo.authorization')

        and: 'the configured server received them'
        redirectingServer.applicationContext.getBean(RedirectingConfigServer).received == [
            'X-Foo': 'foo', 'X-Config-Token': 'vault-token', 'Authorization': 'Bearer oauth-token'
        ]

        cleanup:
        context?.close()
        redirectingServer?.close()
    }

    void 'a redirect to the same origin sends the bearer authorization once'() {
        given:
        EmbeddedServer server = ApplicationContext.run(EmbeddedServer, ['spec.same-origin-redirect': true])

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig([
            'spring.cloud.config.uri'         : server.URL.toString(),
            'spring.cloud.config.bearer-token': 'oauth-token'
        ]))

        then: 'the redirected request carries a single authorization value'
        context.getRequiredProperty('moved.loaded', String) == 'yes'
        server.applicationContext.getBean(SameOriginRedirectingConfigServer).authorizations == ['Bearer oauth-token']

        cleanup:
        context?.close()
        server?.close()
    }

    private Map<String, Object> legacyConfig(Map<String, Object> extra) {
        [
            'micronaut.application.name'     : 'myapp',
            'micronaut.config-client.enabled': true,
            'spring.cloud.config.enabled'    : true,
            'spring.cloud.config.uri'        : configServer.URL.toString()
        ] + extra
    }

    @Controller('/')
    @Requires(property = 'spec.same-origin-redirect')
    static class SameOriginRedirectingConfigServer {
        volatile List<String> authorizations

        @Get('/{applicationName}{/profiles}')
        HttpResponse<?> readValues(String applicationName, @Nullable String profiles) {
            HttpResponse.redirect(URI.create("/moved/$applicationName/$profiles"))
        }

        @Get('/moved/{applicationName}/{profiles}')
        Map<String, Object> moved(String applicationName, String profiles, HttpHeaders headers) {
            authorizations = headers.getAll(HttpHeaders.AUTHORIZATION)
            [
                name           : applicationName,
                profiles       : [profiles],
                propertySources: [[name: 'moved', source: ['moved.loaded': 'yes']]]
            ]
        }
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
}
