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
package io.micronaut.discovery.consul.ssl

import io.micronaut.context.ApplicationContext
import io.micronaut.context.env.Environment
import io.micronaut.context.env.MapPropertySource
import io.micronaut.context.env.PropertySource
import io.micronaut.context.env.PropertySourceImporter
import io.micronaut.core.util.ConnectionString
import io.micronaut.discovery.config.ConfigurationClient
import io.micronaut.discovery.consul.ConsulConfiguration
import io.micronaut.discovery.consul.MockConsulServer
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.discovery.consul.client.v1.KeyValue
import io.micronaut.discovery.consul.config.ConsulConfigurationClient
import io.micronaut.discovery.consul.imports.ConsulPropertySourceImporter
import io.micronaut.http.ssl.AbstractClientSslConfiguration
import io.micronaut.http.ssl.SslConfiguration
import io.micronaut.runtime.server.EmbeddedServer
import reactor.core.publisher.Flux
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification

import javax.net.ssl.SSLHandshakeException
import java.nio.file.Files
import java.security.cert.CertPathBuilderException
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Verifies that {@code consul.client.ssl.*} is applied to the Consul HTTP client.
 */
class ConsulClientSslConfigurationSpec extends Specification {

    static final String PASSWORD = 'changeit'

    @Shared
    Path certDir

    @Shared
    Path keyStore

    @Shared
    Path trustStore

    @Shared
    @AutoCleanup
    EmbeddedServer consulServer

    def setupSpec() {
        certDir = Files.createTempDirectory('consul-ssl')
        keyStore = certDir.resolve('consul-server.p12')
        trustStore = certDir.resolve('consul-trust.p12')
        Path cert = certDir.resolve('consul.crt')
        keytool('-genkeypair', '-alias', 'consul', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2',
            '-dname', 'CN=localhost', '-ext', 'SAN=dns:localhost,ip:127.0.0.1',
            '-keystore', keyStore.toString(), '-storetype', 'PKCS12', '-storepass', PASSWORD, '-keypass', PASSWORD)
        keytool('-exportcert', '-alias', 'consul', '-keystore', keyStore.toString(), '-storetype', 'PKCS12',
            '-storepass', PASSWORD, '-file', cert.toString())
        keytool('-importcert', '-noprompt', '-alias', 'consul', '-file', cert.toString(),
            '-keystore', trustStore.toString(), '-storetype', 'PKCS12', '-storepass', PASSWORD)

        consulServer = ApplicationContext.run(EmbeddedServer, [
            (MockConsulServer.ENABLED)               : true,
            'micronaut.server.ssl.enabled'           : true,
            'micronaut.server.ssl.port'              : -1,
            'micronaut.server.ssl.key-store.path'    : "file:${keyStore}".toString(),
            'micronaut.server.ssl.key-store.password': PASSWORD,
            'micronaut.server.ssl.key-store.type'    : 'PKCS12',
            'micronaut.server.ssl.key.password'      : PASSWORD
        ])
    }

    def cleanupSpec() {
        certDir?.toFile()?.deleteDir()
    }

    void 'consul.client.ssl settings are bound to the Consul HTTP client configuration'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            'consul.client.host'                               : 'localhost',
            'consul.client.secure'                             : true,
            'consul.client.ssl.protocol'                       : 'TLSv1.3',
            'consul.client.ssl.insecure-trust-all-certificates': true,
            'consul.client.ssl.handshake-timeout'              : '5s',
            'consul.client.ssl.key-store.path'                 : 'classpath:consul-client.p12',
            'consul.client.ssl.key-store.password'             : 'key-store-secret',
            'consul.client.ssl.key-store.type'                 : 'PKCS12',
            'consul.client.ssl.key.alias'                      : 'client',
            'consul.client.ssl.key.password'                   : 'key-secret',
            'consul.client.ssl.trust-store.path'               : 'file:/tmp/consul-trust.p12',
            'consul.client.ssl.trust-store.password'           : 'trust-secret',
            'consul.client.ssl.trust-store.type'               : 'JKS'
        ])

        when:
        SslConfiguration ssl = context.getBean(ConsulConfiguration).sslConfiguration

        then:
        ssl instanceof ConsulConfiguration.ConsulSslConfiguration
        ssl.enabled
        ssl.protocol.get() == 'TLSv1.3'
        ((AbstractClientSslConfiguration) ssl).insecureTrustAllCertificates
        ssl.handshakeTimeout.seconds == 5
        ssl.keyStore.path.get() == 'classpath:consul-client.p12'
        ssl.keyStore.password.get() == 'key-store-secret'
        ssl.keyStore.type.get() == 'PKCS12'
        ssl.key.alias.get() == 'client'
        ssl.key.password.get() == 'key-secret'
        ssl.trustStore.path.get() == 'file:/tmp/consul-trust.p12'
        ssl.trustStore.password.get() == 'trust-secret'
        ssl.trustStore.type.get() == 'JKS'

        cleanup:
        context.close()
    }

    void 'consul.client.ssl.enabled=false is honoured'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            'consul.client.host'       : 'localhost',
            'consul.client.ssl.enabled': false
        ])

        expect:
        !context.getBean(ConsulConfiguration).sslConfiguration.enabled

        cleanup:
        context.close()
    }

    void 'without consul.client.ssl the default client SSL configuration is unchanged'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            'consul.client.host': 'localhost'
        ])

        when:
        SslConfiguration ssl = context.getBean(ConsulConfiguration).sslConfiguration

        then:
        !(ssl instanceof ConsulConfiguration.ConsulSslConfiguration)
        ssl.enabled
        !ssl.trustStore.path.isPresent()
        !((AbstractClientSslConfiguration) ssl).insecureTrustAllCertificates

        cleanup:
        context.close()
    }

    void 'the Consul and config clients trust an HTTPS Consul agent using consul.client.ssl.trust-store'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            (ConfigurationClient.ENABLED)           : true,
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ], Environment.TEST)
        ConsulClient client = context.getBean(ConsulClient)

        when:
        Boolean written = Flux.from(client.putValue('config/application/ssl.message', 'secured')).blockFirst()
        List<KeyValue> values = Flux.from(client.readValues('config/application')).blockFirst()

        then:
        written
        values*.key.contains('config/application/ssl.message')

        when: 'the config client reads through the same HTTPS client'
        List<PropertySource> sources = Flux.from(context.getBean(ConsulConfigurationClient).getPropertySources(context.environment)).collectList().block()

        then:
        sources.any { it.get('ssl.message') == 'secured' }

        cleanup:
        context.close()
    }

    void 'the Consul client accepts a self-signed HTTPS Consul agent with insecure-trust-all-certificates'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            'consul.client.host'                               : 'localhost',
            'consul.client.port'                               : consulServer.port,
            'consul.client.secure'                             : true,
            'consul.client.ssl.insecure-trust-all-certificates': true
        ])

        when:
        Boolean written = Flux.from(context.getBean(ConsulClient).putValue('config/application/insecure', 'ok')).blockFirst()

        then:
        written

        cleanup:
        context.close()
    }

    void 'the Consul client rejects the self-signed HTTPS Consul agent without consul.client.ssl'() {
        given:
        ApplicationContext context = ApplicationContext.run([
            'consul.client.host'  : 'localhost',
            'consul.client.port'  : consulServer.port,
            'consul.client.secure': true
        ])

        when:
        Flux.from(context.getBean(ConsulClient).putValue('config/application/untrusted', 'nope')).blockFirst()

        then:
        def e = thrown(Exception)
        def causes = []
        for (Throwable t = e; t != null && !causes.contains(t); t = t.cause) {
            causes << t
        }
        // the certificate of the agent is rejected, rather than the connection failing for another reason
        causes.any { it instanceof SSLHandshakeException || it instanceof CertPathBuilderException || it.message?.contains('PKIX path building failed') }

        cleanup:
        context.close()
    }

    void 'the consul:// import reuses consul.client.ssl settings from the importing configuration'() {
        given:
        EmbeddedServer plainConsul = ApplicationContext.run(EmbeddedServer, [(MockConsulServer.ENABLED): true])
        ApplicationContext importing = ApplicationContext.run([
            'consul.client.ssl.insecure-trust-all-certificates': true,
            'consul.client.ssl.protocol'                       : 'TLSv1.3',
            'consul.client.ssl.trust-store.path'               : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password'           : PASSWORD
        ])
        ConsulPropertySourceImporter importer = new ConsulPropertySourceImporter()
        ConnectionString connectionString = ConnectionString.parse("consul://localhost:${plainConsul.port}/config/application")
        def declaration = importer.newImportDeclaration(connectionString)
        PropertySourceImporter.ImportContext importContext = Stub() {
            environment() >> importing.environment
            connectionString() >> connectionString
            importDeclaration() >> declaration
            parentOrigin() >> null
        }

        when:
        importer.importPropertySource(importContext)
        SslConfiguration ssl = ((ApplicationContext) importer.@applicationContext).getBean(ConsulConfiguration).sslConfiguration

        then:
        ssl instanceof ConsulConfiguration.ConsulSslConfiguration
        ((AbstractClientSslConfiguration) ssl).insecureTrustAllCertificates
        ssl.protocol.get() == 'TLSv1.3'
        ssl.trustStore.path.get() == "file:${trustStore}".toString()
        ssl.trustStore.password.get() == PASSWORD

        cleanup:
        importer.close()
        importing.close()
        plainConsul.close()
    }

    void 'a micronaut.config.import reads Consul over HTTPS at startup with the trust store of the declaring configuration'() {
        given: 'a value written through a client that trusts the agent'
        ApplicationContext writer = ApplicationContext.run([
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ])
        Flux.from(writer.getBean(ConsulClient).putValue('config/https-import/import.message', 'over-https')).blockFirst()

        when: 'the application imports the value at startup, its own configuration declaring the trust store'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'               : "consul://localhost:${consulServer.port}/config/https-import?secure=true".toString(),
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ], Environment.TEST)

        then:
        context.getRequiredProperty('import.message', String) == 'over-https'

        cleanup:
        context?.close()
        writer.close()
    }

    void 'environment variables take precedence over the trust store of an imported file that declares a Consul import'() {
        given: 'a value written through a client that trusts the agent'
        ApplicationContext writer = ApplicationContext.run([
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ])
        Flux.from(writer.getBean(ConsulClient).putValue('config/nested-env-import/import.nested', 'from-variables')).blockFirst()

        and: 'an imported file declaring a trust store that does not exist and the Consul import'
        Path nested = certDir.resolve('nested-env-import.yml')
        Files.writeString(nested, """\
            consul:
              client:
                ssl:
                  trust-store:
                    path: "file:${certDir.resolve('missing-trust.p12')}"
            micronaut:
              config:
                import: "consul://localhost:${consulServer.port}/config/nested-env-import?secure=true"
            """.stripIndent())

        when: 'the environment variables supply the trust store, and the application configuration imports that file'
        ApplicationContext context = ApplicationContext.builder(Environment.TEST)
            .propertySources(
                PropertySource.of('application', ['micronaut.config.import': "file://${nested}".toString()], -300),
                new MapPropertySource('variables', [
                    'CONSUL_CLIENT_SSL_TRUST_STORE_PATH'    : "file:${trustStore}".toString(),
                    'CONSUL_CLIENT_SSL_TRUST_STORE_PASSWORD': PASSWORD,
                    'CONSUL_CLIENT_SSL_TRUST_STORE_TYPE'    : 'PKCS12'
                ]) {
                    @Override
                    int getOrder() {
                        -200
                    }

                    @Override
                    PropertySource.PropertyConvention getConvention() {
                        PropertySource.PropertyConvention.ENVIRONMENT_VARIABLE
                    }
                })
            .start()

        then:
        context.getRequiredProperty('import.nested', String) == 'from-variables'

        cleanup:
        context?.close()
        writer.close()
    }

    void 'an imported file declaring a Consul import overrides the trust store of the configuration that imports it when another declares imports (#importForm)'() {
        given: 'a value written through a client that trusts the agent'
        ApplicationContext writer = ApplicationContext.run([
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ])
        Flux.from(writer.getBean(ConsulClient).putValue('config/two-roots-import/import.nested', 'from-nested-file')).blockFirst()

        and: 'an unrelated imported file, and an imported file declaring the working trust store and the Consul import'
        Path unrelated = certDir.resolve('two-roots-unrelated.yml')
        Files.writeString(unrelated, 'unrelated: true\n')
        Path nested = certDir.resolve('two-roots-nested.yml')
        Files.writeString(nested, """\
            consul:
              client:
                ssl:
                  trust-store:
                    path: "file:${trustStore}"
                    password: "${PASSWORD}"
                    type: PKCS12
            micronaut:
              config:
                import: "consul://localhost:${consulServer.port}/config/two-roots-import?secure=true"
            """.stripIndent())

        and: 'the import of the nested file by the profile configuration, in the given form'
        Map<String, Object> profileImport = [:]
        switch (importForm) {
            case 'literal path':
                profileImport['micronaut.config.import'] = "file://${nested}".toString()
                break
            case 'upper-case scheme':
                // Core finds the provider whatever its case
                profileImport['micronaut.config.import'] = "FILE://${nested}".toString()
                break
            case 'intermediate file after many other imports':
                // more files than the trace once followed precede the one that leads to the nested file
                70.times { int i ->
                    Path sibling = certDir.resolve("two-roots-sibling-${i}.yml")
                    Files.writeString(sibling, "sibling${i}: true\n")
                    profileImport["micronaut.config.import[${i}]".toString()] = "file://${sibling}".toString()
                }
                Path wideIntermediate = certDir.resolve('two-roots-wide-intermediate.yml')
                Files.writeString(wideIntermediate, "micronaut:\n  config:\n    import: 'file://${nested}'\n")
                profileImport['micronaut.config.import[70]'] = "file://${wideIntermediate}".toString()
                break
            case 'placeholder':
                profileImport['nested.path'] = nested.toString()
                profileImport['micronaut.config.import'] = 'file://${nested.path}'
                break
            case 'placeholder defined by an intermediate file':
                // the intermediate file defines the path its own import expands
                Path intermediate = certDir.resolve('two-roots-intermediate.yml')
                Files.writeString(intermediate, "nested:\n  path: \"${nested}\"\nmicronaut:\n  config:\n    import: 'file://\${nested.path}'\n")
                profileImport['micronaut.config.import'] = "file://${intermediate}".toString()
                break
            case 'relative path in an intermediate file':
                // the intermediate file imports the nested file by a path relative to their directory
                Path directory = Files.createDirectories(certDir.resolve('two-roots-relative'))
                Files.copy(nested, directory.resolve('nested.yml'), StandardCopyOption.REPLACE_EXISTING)
                Path intermediate = directory.resolve('intermediate.yml')
                Files.writeString(intermediate, "micronaut:\n  config:\n    import: 'file://nested.yml'\n")
                profileImport['micronaut.config.import'] = "file://${intermediate}".toString()
                break
            case 'path defined by an import of an earlier file':
                // the profile imports a file, whose own import defines the path a later file of the profile imports
                Path first = certDir.resolve('two-roots-first.yml')
                Path firstChild = certDir.resolve('two-roots-first-child.yml')
                Path second = certDir.resolve('two-roots-second.yml')
                Files.writeString(firstChild, "nested:\n  path: \"${nested}\"\n")
                Files.writeString(first, "micronaut:\n  config:\n    import: 'file://${firstChild}'\n")
                Files.writeString(second, "micronaut:\n  config:\n    import: 'file://\${nested.path}'\n")
                profileImport['micronaut.config.import'] = ["file://${first}".toString(), "file://${second}".toString()]
                break
            case 'indexed imports declared out of order':
                // as the earlier case, with the second file declared at index 1 before the first file at index 0
                Path first = certDir.resolve('two-roots-indexed-first.yml')
                Path firstChild = certDir.resolve('two-roots-indexed-first-child.yml')
                Path second = certDir.resolve('two-roots-indexed-second.yml')
                Files.writeString(firstChild, "nested:\n  path: \"${nested}\"\n")
                Files.writeString(first, "micronaut:\n  config:\n    import: 'file://${firstChild}'\n")
                Files.writeString(second, "micronaut:\n  config:\n    import: 'file://\${nested.path}'\n")
                profileImport['micronaut.config.import[1]'] = "file://${second}".toString()
                profileImport['micronaut.config.import[0]'] = "file://${first}".toString()
                break
            case 'structured import of an intermediate file':
                // the profile declares the import of the intermediate file by its provider and resource path
                Path intermediate = certDir.resolve('two-roots-structured-intermediate.yml')
                Files.writeString(intermediate, "micronaut:\n  config:\n    import: 'file://${nested}'\n")
                profileImport['micronaut.config.import[0].provider'] = 'file'
                profileImport['micronaut.config.import[0].resource-path'] = intermediate.toString()
                break
            case 'structured import of the nested file':
                profileImport['micronaut.config.import[0].provider'] = 'file'
                profileImport['micronaut.config.import[0].resource-path'] = nested.toString()
                break
            case 'structured import with an upper-case provider':
                // Core finds the provider whatever its case
                profileImport['micronaut.config.import[0].provider'] = 'FILE'
                profileImport['micronaut.config.import[0].resource-path'] = nested.toString()
                break
        }

        when: 'the base configuration imports the unrelated file, and the profile configuration a missing trust store and the nested file'
        ApplicationContext context = ApplicationContext.builder(Environment.TEST)
            .propertySources(
                PropertySource.of('application', ['micronaut.config.import': "file://${unrelated}".toString()], -300),
                PropertySource.of('application-prod', [
                    'consul.client.ssl.trust-store.path'    : "file:${certDir.resolve('missing-trust.p12')}".toString(),
                    'consul.client.ssl.trust-store.password': PASSWORD,
                    'consul.client.ssl.trust-store.type'    : 'PKCS12'
                ] + profileImport, -250))
            .start()

        then:
        context.getRequiredProperty('import.nested', String) == 'from-nested-file'
        context.getRequiredProperty('unrelated', Boolean)

        cleanup:
        context?.close()
        writer.close()

        where:
        importForm << ['literal path', 'placeholder', 'placeholder defined by an intermediate file', 'relative path in an intermediate file', 'path defined by an import of an earlier file', 'indexed imports declared out of order', 'structured import of an intermediate file', 'structured import of the nested file', 'structured import with an upper-case provider', 'upper-case scheme', 'intermediate file after many other imports']
    }

    void 'a micronaut.config.import declared in an imported file reads Consul over HTTPS with the trust store of that file'() {
        given: 'a value written through a client that trusts the agent'
        ApplicationContext writer = ApplicationContext.run([
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ])
        Flux.from(writer.getBean(ConsulClient).putValue('config/nested-https-import/import.nested', 'nested-over-https')).blockFirst()

        and: 'an imported file declaring both the trust store and the Consul import'
        Path nested = certDir.resolve('nested-import.yml')
        Files.writeString(nested, """\
            consul:
              client:
                ssl:
                  trust-store:
                    path: "file:${trustStore}"
                    password: "${PASSWORD}"
                    type: PKCS12
            micronaut:
              config:
                import: "consul://localhost:${consulServer.port}/config/nested-https-import?secure=true"
            """.stripIndent())

        when: 'the application configuration only imports that file'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "file://${nested}".toString()
        ], Environment.TEST)

        then:
        context.getRequiredProperty('import.nested', String) == 'nested-over-https'

        cleanup:
        context?.close()
        writer.close()
    }

    void 'an optional classpath import listed in the configuration reads Consul over HTTPS with the trust store of the imported resource'() {
        given: 'a value written through a client that trusts the agent'
        ApplicationContext writer = ApplicationContext.run([
            'consul.client.host'                    : 'localhost',
            'consul.client.port'                    : consulServer.port,
            'consul.client.secure'                  : true,
            'consul.client.ssl.trust-store.path'    : "file:${trustStore}".toString(),
            'consul.client.ssl.trust-store.password': PASSWORD,
            'consul.client.ssl.trust-store.type'    : 'PKCS12'
        ])
        Flux.from(writer.getBean(ConsulClient).putValue('config/classpath-import/import.nested', 'from-classpath')).blockFirst()

        and: 'a classpath resource declaring both the trust store and the Consul import'
        Path classpathDir = Files.createDirectories(certDir.resolve('classpath'))
        Files.writeString(classpathDir.resolve('classpath-import.yml'), """\
            consul:
              client:
                ssl:
                  trust-store:
                    path: "file:${trustStore}"
                    password: "${PASSWORD}"
                    type: PKCS12
            micronaut:
              config:
                import: "consul://localhost:${consulServer.port}/config/classpath-import?secure=true"
            """.stripIndent())
        URLClassLoader classLoader = new URLClassLoader([classpathDir.toUri().toURL()] as URL[], getClass().classLoader)

        when: 'the application configuration lists an optional import of that resource'
        ApplicationContext context = ApplicationContext.builder(Environment.TEST)
            .classLoader(classLoader)
            .propertySources(PropertySource.of('application', ['micronaut.config.import': ['optional:classpath://classpath-import.yml']], -300))
            .start()

        then:
        context.getRequiredProperty('import.nested', String) == 'from-classpath'

        cleanup:
        context?.close()
        writer.close()
        classLoader.close()
    }

    void 'the consul:// import binds consul.client.ssl settings set as environment variables and keeps the precedence of the sources'() {
        given:
        EmbeddedServer plainConsul = ApplicationContext.run(EmbeddedServer, [(MockConsulServer.ENABLED): true])
        ApplicationContext importing = ApplicationContext.builder()
            .propertySources(
                PropertySource.of('defaults', [
                    'consul.client.ssl.protocol'            : 'TLSv1.2',
                    'consul.client.ssl.trust-store.password': 'from-defaults'
                ], 100),
                PropertySource.of('overrides', [
                    'consul.client.ssl.trust-store.password': 'from-overrides'
                ], 200),
                new MapPropertySource('variables', ['CONSUL_CLIENT_SSL_KEY_STORE_PASSWORD': 'from-variable']) {
                    @Override
                    PropertySource.PropertyConvention getConvention() {
                        PropertySource.PropertyConvention.ENVIRONMENT_VARIABLE
                    }

                })
            .start()
        ConsulPropertySourceImporter importer = new ConsulPropertySourceImporter()
        ConnectionString connectionString = ConnectionString.parse("consul://localhost:${plainConsul.port}/config/application")
        def declaration = importer.newImportDeclaration(connectionString)
        PropertySourceImporter.ImportContext importContext = Stub() {
            environment() >> importing.environment
            connectionString() >> connectionString
            importDeclaration() >> declaration
            parentOrigin() >> null
        }

        when:
        importer.importPropertySource(importContext)
        SslConfiguration ssl = ((ApplicationContext) importer.@applicationContext).getBean(ConsulConfiguration).sslConfiguration

        then: 'the environment variable is bound and the sources keep their precedence'
        ssl.keyStore.password.get() == 'from-variable'
        ssl.trustStore.password.get() == 'from-overrides'
        ssl.protocol.get() == 'TLSv1.2'

        cleanup:
        importer.close()
        importing.close()
        plainConsul.close()
    }

    static void keytool(String... args) {
        String keytool = Path.of(System.getProperty('java.home'), 'bin', 'keytool').toString()
        Process process = new ProcessBuilder([keytool, *args]).redirectErrorStream(true).start()
        String output = process.inputStream.text
        if (process.waitFor() != 0) {
            throw new IllegalStateException("keytool ${args.toList()} failed: ${output}")
        }
    }
}
