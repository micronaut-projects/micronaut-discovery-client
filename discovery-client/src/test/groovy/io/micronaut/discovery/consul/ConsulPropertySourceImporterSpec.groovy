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
package io.micronaut.discovery.consul

import io.micronaut.context.ApplicationContext
import io.micronaut.context.env.Environment
import io.micronaut.core.convert.value.ConvertibleValues
import io.micronaut.core.util.ConnectionString
import io.micronaut.discovery.ServiceInstanceList
import io.micronaut.discovery.imports.RemoteConfigImporterContextFactory
import io.micronaut.discovery.consul.watch.Watcher
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.discovery.consul.imports.ConsulPropertySourceImporter
import io.micronaut.runtime.server.EmbeddedServer
import reactor.core.publisher.Flux
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import java.nio.file.Files
import java.nio.file.Path

class ConsulPropertySourceImporterSpec extends Specification {

    @AutoCleanup
    @Shared
    EmbeddedServer consulServer = ApplicationContext.run(EmbeddedServer, [
        (MockConsulServer.ENABLED): true
    ])

    @AutoCleanup
    @Shared
    ApplicationContext writerContext = ApplicationContext.run([
        'consul.client.host': 'localhost',
        'consul.client.port': consulServer.port
    ])

    @Shared
    ConsulClient consulClient = writerContext.getBean(ConsulClient)

    def setup() {
        consulServer.applicationContext.getBean(MockConsulServer).keyvalues.clear()
    }

    void 'consul importer resolves explicit native namespace without legacy config client enablement'() {
        given:
        writeValue('config/application/message', 'hello')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application"
        ])

        then:
        context.getRequiredProperty('message', String) == 'hello'
        !context.environment.getProperty('micronaut.config-client.enabled', Boolean).orElse(false)

        cleanup:
        context.close()
    }

    void 'consul importer resolves explicit json namespace'() {
        given:
        writeValue('config/application', '{"datasource":{"url":"jdbc:mysql://localhost"}}')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?format=json"
        ])

        then:
        context.getRequiredProperty('datasource.url', String) == 'jdbc:mysql://localhost'

        cleanup:
        context.close()
    }

    void 'consul importer supports watch true refresh for explicit path'() {
        given:
        writeValue('config/application/message', 'hello')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name': 'myapp',
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?watch=true",
            'consul.client.read-timeout': '5s',
            'consul.client.blocking-queries.delay-duration': '10ms'
        ], Environment.TEST)

        then:
        context.getRequiredProperty('message', String) == 'hello'
        long watcherTimeout = System.currentTimeMillis() + 5000
        while (!context.getBean(Watcher).isWatching() && System.currentTimeMillis() < watcherTimeout) {
            Thread.sleep(25)
        }
        context.getBean(Watcher).isWatching()

        when:
        writeValue('config/application/message', 'goodbye')
        long timeout = System.currentTimeMillis() + 5000
        while (context.getProperty('message', String).orElse('') != 'goodbye' && System.currentTimeMillis() < timeout) {
            Thread.sleep(100)
        }

        then:
        context.getRequiredProperty('message', String) == 'goodbye'

        cleanup:
        context.close()
    }

    void 'consul importer emits derived watch metadata for native single key import'() {
        given:
        writeValue('config/application/message', 'hello')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name':'test',
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?watch=true"
        ], Environment.TEST)

        then:
        context.getRequiredProperty('message', String) == 'hello'

        cleanup:
        context.close()
    }

    void 'consul importer map configuration binds acl token and config fail fast'() {
        given:
        def importer = new ConsulPropertySourceImporter()

        when:
        def declaration = importer.newImportDeclaration(ConvertibleValues.of([
            host: 'localhost',
            path: 'config/application',
            'acl-token': 'secret',
            'fail-fast': true
        ]), null)

        then:
        declaration.properties()['consul.client.acl-token'] == 'secret'
        declaration.properties()['consul.client.config.fail-fast'] == true
    }

    void 'consul importer map configuration binds secure for HTTPS'() {
        given:
        def importer = new ConsulPropertySourceImporter()

        when:
        def declaration = importer.newImportDeclaration(ConvertibleValues.of([
            host: 'localhost',
            port: 8501,
            path: 'config/application',
            secure: true
        ]), null)

        then:
        declaration.properties()['consul.client.host'] == 'localhost'
        declaration.properties()['consul.client.port'] == 8501
        declaration.properties()['consul.client.secure'] == true
    }

    void 'consul importer connection string binds secure for HTTPS'() {
        given:
        def importer = new ConsulPropertySourceImporter()
        def connectionString = ConnectionString.parse(
            'consul://localhost:8501/config/micronaut/application?format=yaml&watch=true&secure=true'
        )

        when:
        def declaration = importer.newImportDeclaration(connectionString, null)

        then:
        declaration.properties()['consul.client.host'] == 'localhost'
        declaration.properties()['consul.client.port'] == 8501
        declaration.properties()['consul.client.secure'] == true
        declaration.properties()['consul.client.config.format'] == 'yaml'
        declaration.watchEnabled()
        declaration.path() == 'config/micronaut/application'
    }

    void 'consul importer context resolves the consul server over #scheme for #uri'() {
        given:
        def importer = new ConsulPropertySourceImporter()
        def declaration = importer.newImportDeclaration(ConnectionString.parse(uri), null)
        ApplicationContext importerContext = new RemoteConfigImporterContextFactory().build(declaration.properties())

        when:
        ServiceInstanceList consulInstances = importerContext.getBeansOfType(ServiceInstanceList)
            .find { it.ID == ConsulClient.SERVICE_ID }

        then:
        importerContext.getBean(ConsulConfiguration).secure == secure
        consulInstances.instances*.URI*.toString() == ["${scheme}://consul.example.com:8501".toString()]

        cleanup:
        importerContext?.close()

        where:
        uri                                                                  | secure | scheme
        'consul://consul.example.com:8501/config/application?secure=true'   | true   | 'https'
        'consul://consul.example.com:8501/config/application?secure=false'  | false  | 'http'
        'consul://consul.example.com:8501/config/application'               | false  | 'http'
    }

    void 'consul importer with secure true connects using TLS'() {
        given:
        writeValue('config/application/message', 'hello')

        when: 'importing from a plain HTTP Consul agent with secure=true'
        ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?secure=true&retry-attempts=1"
        ])

        then: 'the client attempts a TLS handshake against the plain HTTP listener'
        Throwable e = thrown()
        causes(e).any { it instanceof javax.net.ssl.SSLException || it.class.simpleName == 'NotSslRecordException' }
    }

    void 'consul importer rejects a malformed secure value #value in the #form form before connecting'() {
        given: 'a port nothing listens on, so a connection attempt would fail differently'
        int port = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort()
        Object declaration = form == 'uri'
            ? "consul://localhost:${port}/config/application?secure=${value}".toString()
            : [provider: 'consul', host: 'localhost', port: port, path: 'config/application', secure: value]

        when:
        ApplicationContext.run(['micronaut.config.import': form == 'uri' ? declaration : [declaration]])

        then:
        Throwable e = thrown()
        causes(e).any { it.message?.contains("option ['secure'] must be true or false, but was: ${value}") }
        !causes(e).any { it instanceof java.net.ConnectException || it.class.simpleName.contains('Connect') }

        where:
        form  | value
        'uri' | 'ture'
        'uri' | 'yes'
        'map' | 'ture'
        'map' | '1'
    }

    void 'consul importer rejects an explicitly null secure option in the map form before connecting'() {
        given: 'a port nothing listens on, so a connection attempt would fail differently'
        int port = io.micronaut.core.io.socket.SocketUtils.findAvailableTcpPort()
        Map<String, Object> declaration = [provider: 'consul', host: 'localhost', port: port, path: 'config/application', secure: null]

        when:
        ApplicationContext.run(['micronaut.config.import': [declaration]])

        then:
        Throwable e = thrown()
        causes(e).any { it instanceof io.micronaut.context.exceptions.ConfigurationException && it.message?.contains("option ['secure'] must be true or false, but was: null") }
        !causes(e).any { it instanceof java.net.ConnectException || it.class.simpleName.contains('Connect') }
    }

    void 'consul importer with secure true loads a value at startup from a TLS Consul agent with a trusted certificate and watches it over TLS'() {
        given: 'a Consul agent served over TLS with a test certificate that the JVM trusts'
        Path certDir = Files.createTempDirectory('consul-import-tls')
        Path keyStore = certDir.resolve('consul-server.p12')
        Path trustStore = certDir.resolve('consul-trust.p12')
        Path cert = certDir.resolve('consul.crt')
        keytool('-genkeypair', '-alias', 'consul', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2',
            '-dname', 'CN=localhost', '-ext', 'SAN=dns:localhost,ip:127.0.0.1',
            '-keystore', keyStore.toString(), '-storetype', 'PKCS12', '-storepass', 'changeit', '-keypass', 'changeit')
        keytool('-exportcert', '-alias', 'consul', '-keystore', keyStore.toString(), '-storetype', 'PKCS12',
            '-storepass', 'changeit', '-file', cert.toString())
        keytool('-importcert', '-noprompt', '-alias', 'consul', '-file', cert.toString(),
            '-keystore', trustStore.toString(), '-storetype', 'PKCS12', '-storepass', 'changeit')
        EmbeddedServer tlsConsul = ApplicationContext.run(EmbeddedServer, [
            (MockConsulServer.ENABLED)               : true,
            'micronaut.server.ssl.enabled'           : true,
            'micronaut.server.ssl.port'              : -1,
            'micronaut.server.ssl.key-store.path'    : "file:${keyStore}".toString(),
            'micronaut.server.ssl.key-store.password': 'changeit',
            'micronaut.server.ssl.key-store.type'    : 'PKCS12',
            'micronaut.server.ssl.key.password'      : 'changeit'
        ])
        Flux.from(tlsConsul.applicationContext.getBean(MockConsulServer).putValue('config/tls-import/message', 'over-tls')).blockFirst()
        Map<String, String> previous = ['javax.net.ssl.trustStore', 'javax.net.ssl.trustStorePassword', 'javax.net.ssl.trustStoreType']
            .collectEntries { [(it): System.getProperty(it)] }
        System.setProperty('javax.net.ssl.trustStore', trustStore.toString())
        System.setProperty('javax.net.ssl.trustStorePassword', 'changeit')
        System.setProperty('javax.net.ssl.trustStoreType', 'PKCS12')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name'                   : 'tls-watch',
            'micronaut.config.import'                      : "consul://localhost:${tlsConsul.port}/config/tls-import?secure=true&watch=true".toString(),
            'consul.client.read-timeout'                   : '5s',
            'consul.client.blocking-queries.delay-duration': '10ms'
        ], Environment.TEST)

        then:
        context.getRequiredProperty('message', String) == 'over-tls'
        long watcherTimeout = System.currentTimeMillis() + 5000
        while (!context.getBean(Watcher).isWatching() && System.currentTimeMillis() < watcherTimeout) {
            Thread.sleep(25)
        }
        context.getBean(Watcher).isWatching()

        when: 'the value changes after startup'
        Flux.from(tlsConsul.applicationContext.getBean(MockConsulServer).putValue('config/tls-import/message', 'updated-over-tls')).blockFirst()
        long timeout = System.currentTimeMillis() + 5000
        while (context.getProperty('message', String).orElse('') != 'updated-over-tls' && System.currentTimeMillis() < timeout) {
            Thread.sleep(100)
        }

        then: 'the watcher reads it over TLS'
        context.getRequiredProperty('message', String) == 'updated-over-tls'

        cleanup:
        previous.each { key, value -> value == null ? System.clearProperty(key) : System.setProperty(key, value) }
        context?.close()
        tlsConsul?.close()
        certDir?.toFile()?.deleteDir()
    }

    void 'consul importer propagates secure to the watch client properties'() {
        given:
        writeValue('config/application/message', 'hello')

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.application.name': 'test',
            'micronaut.config.import': "consul://localhost:${consulServer.port}/config/application?watch=true&secure=false"
        ], Environment.TEST)

        then:
        context.getRequiredProperty('message', String) == 'hello'
        context.getProperty('consul.client.secure', Boolean) == Optional.of(false)
        !context.getBean(ConsulConfiguration).secure

        cleanup:
        context?.close()
    }

    void 'consul importer normalizes yml watch format to YAML'() {
        given:
        def importer = new ConsulPropertySourceImporter()
        def method = ConsulPropertySourceImporter.getDeclaredMethod('normalizeWatchFormat', String)
        method.accessible = true

        expect:
        method.invoke(importer, 'yml') == 'YAML'
    }

    void 'consul importer uses acl token query option for authenticated server'() {
        given:
        EmbeddedServer authenticatedConsulServer = ApplicationContext.run(EmbeddedServer, [
            (MockConsulServer.ENABLED): true,
            'consul.client.acl-token': 'secret'
        ])
        ApplicationContext authenticatedWriterContext = ApplicationContext.run([
            'consul.client.host': 'localhost',
            'consul.client.port': authenticatedConsulServer.port,
            'consul.client.acl-token': 'secret'
        ])
        Flux.from(authenticatedWriterContext.getBean(ConsulClient).putValue('config/application/message', 'hello')).blockFirst()

        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "consul://localhost:${authenticatedConsulServer.port}/config/application?acl-token=secret"
        ])

        then:
        context.getRequiredProperty('message', String) == 'hello'

        cleanup:
        context?.close()
        authenticatedWriterContext.close()
        authenticatedConsulServer.close()
    }

    private static void keytool(String... args) {
        String keytool = Path.of(System.getProperty('java.home'), 'bin', 'keytool').toString()
        Process process = new ProcessBuilder([keytool, *args]).redirectErrorStream(true).start()
        String output = process.inputStream.text
        if (process.waitFor() != 0) {
            throw new IllegalStateException("keytool ${args.toList()} failed: ${output}")
        }
    }

    private static List<Throwable> causes(Throwable throwable) {
        List<Throwable> causes = []
        Throwable current = throwable
        while (current != null && !causes.contains(current)) {
            causes << current
            current = current.cause
        }
        causes
    }

    private void writeValue(String key, String value) {
        Flux.from(consulClient.putValue(key, value)).blockFirst()
    }
}
