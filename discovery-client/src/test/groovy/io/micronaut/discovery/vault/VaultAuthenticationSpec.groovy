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
package io.micronaut.discovery.vault

import io.micronaut.context.ApplicationContext
import io.micronaut.context.env.Environment
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.core.convert.value.ConvertibleValues
import io.micronaut.discovery.vault.config.auth.AppRoleVaultTokenSupplier
import io.micronaut.discovery.vault.config.auth.KubernetesVaultTokenSupplier
import io.micronaut.discovery.vault.config.auth.StaticVaultTokenSupplier
import io.micronaut.discovery.vault.config.auth.VaultTokenSupplier
import io.micronaut.discovery.vault.config.auth.VaultLoginResponse
import io.micronaut.discovery.vault.config.auth.VaultSharedLogins
import io.micronaut.discovery.vault.config.VaultConfigurationClient
import io.micronaut.context.env.PropertySource
import io.micronaut.context.env.ConfigImportPropertySourcesLocator
import io.micronaut.core.util.ConnectionString
import example.vault.ConfiguredVaultTokenSupplier
import reactor.core.publisher.Flux
import io.micronaut.discovery.vault.imports.VaultPropertySourceImporter
import io.micronaut.runtime.server.EmbeddedServer
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.environment.RestoreSystemProperties

import java.nio.file.Files
import java.nio.file.Path

@RestoreSystemProperties
class VaultAuthenticationSpec extends Specification {

    @Shared
    @AutoCleanup
    EmbeddedServer vaultServer = ApplicationContext.run(EmbeddedServer, [(MockingVaultAuthController.ENABLED): true])

    @TempDir
    Path tempDir

    MockingVaultAuthController controller

    void setup() {
        System.setProperty(Environment.BOOTSTRAP_CONTEXT_PROPERTY, 'true')
        controller = vaultServer.applicationContext.getBean(MockingVaultAuthController)
        controller.reset()
        VaultSharedLogins.clear()
    }

    void 'static token remains the default authentication method'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.token': MockingVaultAuthController.STATIC_TOKEN
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-static-token'
        context.getBean(VaultTokenSupplier) instanceof StaticVaultTokenSupplier
        controller.logins.get() == 0

        cleanup:
        context?.close()
    }

    void 'legacy client logs in with Kubernetes auth using the service account token file'() {
        given:
        Path jwtFile = writeJwt()

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.authentication': 'KUBERNETES',
            'vault.client.kubernetes.role': MockingVaultAuthController.KUBERNETES_ROLE,
            'vault.client.kubernetes.service-account-token-file': jwtFile.toString()
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        context.getRequiredProperty('myapp-secret', String) == 'present'
        context.getBean(VaultTokenSupplier) instanceof KubernetesVaultTokenSupplier
        controller.logins.get() == 1

        cleanup:
        context?.close()
    }

    void 'a Kubernetes login is only shared with the contexts that present the same service account token'() {
        given:
        Path jwtFile = writeJwt()
        Map<String, Object> config = legacyConfig() + [
            'vault.client.authentication': 'KUBERNETES',
            'vault.client.kubernetes.role': MockingVaultAuthController.KUBERNETES_ROLE,
            'vault.client.kubernetes.service-account-token-file': jwtFile.toString()
        ]
        ApplicationContext first = ApplicationContext.run(config)

        expect:
        first.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        controller.logins.get() == 1

        when: 'the token file now holds a service account token that Vault rejects'
        Files.writeString(jwtFile, 'another-service-account-jwt\n')
        ApplicationContext.run(config)

        then: 'the context logs in with its own token, which Vault rejects, instead of reusing the login of the first one'
        ConfigurationException e = thrown()
        e.message.contains('Vault Kubernetes login')
        controller.logins.get() == 2

        cleanup:
        first?.close()
    }

    void 'legacy client logs in with AppRole auth on a custom mount path'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.authentication': 'approle',
            'vault.client.app-role.role-id': MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': MockingVaultAuthController.SECRET_ID,
            'vault.client.app-role.path': 'custom-approle'
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        context.getBean(VaultTokenSupplier) instanceof AppRoleVaultTokenSupplier
        controller.logins.get() == 1

        cleanup:
        context?.close()
    }

    void 'a user supplied VaultTokenSupplier bean replaces the built-in authentication'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            (CustomVaultTokenSupplier.ENABLED): true,
            'vault.client.token': 'ignored'
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-custom-token'
        context.getBean(VaultTokenSupplier) instanceof CustomVaultTokenSupplier

        cleanup:
        context?.close()
    }

    void 'legacy client fails when the Vault login is rejected'() {
        when:
        ApplicationContext.run(legacyConfig() + [
            'vault.client.authentication': 'APPROLE',
            'vault.client.app-role.role-id': MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': 'wrong'
        ])

        then:
        ConfigurationException e = thrown()
        e.message.contains('Vault AppRole login')
    }

    void 'Kubernetes auth requires a role'() {
        given:
        Path jwtFile = writeJwt()

        when:
        ApplicationContext.run(legacyConfig() + [
            'vault.client.authentication': 'KUBERNETES',
            'vault.client.kubernetes.service-account-token-file': jwtFile.toString()
        ])

        then:
        ConfigurationException e = thrown()
        e.message.contains('vault.client.kubernetes.role')
    }

    void 'vault import logs in once with a single-use AppRole secret ID when the bootstrap context is enabled'() {
        given: 'a secret ID that can only be used for one login'
        controller.singleUseSecretId = true

        when: 'the import is resolved by the bootstrap context and by the application context'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                "&authentication=approle").toString(),
            'vault.client.app-role.role-id'  : MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': MockingVaultAuthController.SECRET_ID
        ])

        then: 'the login of the bootstrap context is reused by the application context'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        controller.logins.get() == 1

        cleanup:
        context?.close()
    }

    void 'vault import logs in once with Kubernetes options from the import URI when the bootstrap context is enabled'() {
        given:
        Path jwtFile = writeJwt()

        when: 'the import is resolved by the bootstrap context and by the application context'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                "&authentication=kubernetes&kubernetes-role=${MockingVaultAuthController.KUBERNETES_ROLE}&kubernetes-path=k8s/cluster-a" +
                "&service-account-token-file=${jwtFile}").toString()
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        controller.logins.get() == 1

        cleanup:
        context?.close()
    }

    void 'legacy client logs in again once the lease of its token has ended'() {
        given: 'tokens with a lease of one second'
        controller.leaseSeconds = 1

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.authentication': 'APPROLE',
            'vault.client.app-role.role-id': MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': MockingVaultAuthController.SECRET_ID
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        controller.logins.get() == 1

        when: 'the configuration is read again, as on a refresh, after the lease has ended'
        Thread.sleep(1200)
        List<PropertySource> sources = Flux.from(context.getBean(VaultConfigurationClient).getPropertySources(context.environment)).collectList().block()

        then: 'the expired token is not reused'
        controller.logins.get() == 2
        sources.any { it.get('auth-secret') == 'loaded-with-approle-client-token' }

        cleanup:
        context?.close()
    }

    void 'a token supplier of the application used by an import is configured by the configuration of the application'() {
        given:
        Path jwtFile = tempDir.resolve('gcp-jwt')
        Files.writeString(jwtFile, MockingVaultAuthController.GCP_JWT + '\n')

        when:
        ApplicationContext context = ApplicationContext.run([
            (ConfiguredVaultTokenSupplier.JWT_FILE): jwtFile.toString(),
            'micronaut.config.import'              : "vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}".toString()
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-gcp-client-token'

        cleanup:
        context?.close()
    }

    void 'a token supplier of the application is configured by the imported file that declares the vault import'() {
        given: 'an imported file that configures the token supplier and declares the vault import'
        Path jwtFile = tempDir.resolve('gcp-jwt')
        Files.writeString(jwtFile, MockingVaultAuthController.GCP_JWT + '\n')
        Path imported = tempDir.resolve('vault-import.properties')
        Files.writeString(imported, """\
${ConfiguredVaultTokenSupplier.JWT_FILE}=${jwtFile}
micronaut.config.import=vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}
""")

        when:
        ApplicationContext context = ApplicationContext.builder()
            .propertySources(PropertySource.of('application', ['micronaut.config.import': "file://${imported}".toString()], -300))
            .start()

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-gcp-client-token'

        cleanup:
        context?.close()
    }

    void 'the property source registered for a vault import is named without the AppRole credentials'() {
        when: 'the AppRole credentials are configured as properties of the application'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'        : ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                "&authentication=approle").toString(),
            'vault.client.app-role.role-id'  : MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': MockingVaultAuthController.SECRET_ID
        ])
        // the imported sources as Core names them and adds them to the environment, which does not list them
        PropertySource source = new ConfigImportPropertySourcesLocator().load(context.environment).find { it.get('auth-secret') != null }

        then: 'the source Core registers names neither credential'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        source != null
        source.name.startsWith("vault://localhost:${vaultServer.port}/application")
        source.origin.location() == source.name
        [source.name, source.origin.location()].every { String value ->
            !value.contains(MockingVaultAuthController.ROLE_ID) && !value.contains(MockingVaultAuthController.SECRET_ID)
        }

        cleanup:
        context?.close()
    }

    void 'a vault import reads the AppRole credentials of a file imported before it'() {
        given: 'a file with the AppRole credentials'
        Path credentials = tempDir.resolve('vault-credentials.properties')
        Files.writeString(credentials, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")

        when: 'the application imports the file and then Vault'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "file://${credentials.toAbsolutePath()}".toString(),
                ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                    "&authentication=approle").toString()
            ]
        ])

        then: 'the import logs in with the credentials of the file'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'

        cleanup:
        context?.close()
    }

    void 'a vault import does not read the AppRole credentials of a file imported after it'() {
        given: 'a file with the AppRole credentials, and one with other credentials'
        Path before = tempDir.resolve('vault-before.properties')
        Files.writeString(before, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        Path after = tempDir.resolve('vault-after.properties')
        Files.writeString(after, 'vault.client.app-role.role-id=wrong-role\nvault.client.app-role.secret-id=wrong-secret\n')

        when: 'the application imports the first file, then Vault, then the other file'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "file://${before.toAbsolutePath()}".toString(),
                ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                    "&authentication=approle").toString(),
                "file://${after.toAbsolutePath()}".toString()
            ]
        ])

        then: 'the import logs in with the credentials of the file imported before it'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'

        cleanup:
        context?.close()
    }

    void 'a file imported by two property sources gives its AppRole credentials the higher precedence'() {
        given: 'a file with the AppRole credentials'
        Path credentials = tempDir.resolve('vault-shared-credentials.properties')
        Files.writeString(credentials, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        String file = "file://${credentials.toAbsolutePath()}".toString()

        when: 'a source imports the file, a source above it sets other credentials, and the highest imports the file and Vault'
        ApplicationContext context = ApplicationContext.builder()
            .propertySources(
                PropertySource.of('low', ['micronaut.config.import': [file]], 100),
                PropertySource.of('intermediate', ['vault.client.app-role.role-id': 'wrong-role', 'vault.client.app-role.secret-id': 'wrong-secret'], 200),
                PropertySource.of('high', ['micronaut.config.import': [file,
                    ("vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
                        "&authentication=approle").toString()]], 300))
            .start()

        then: 'the credentials of the file imported by the highest source override the intermediate ones'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'

        cleanup:
        context?.close()
    }

    void 'a structured vault import reads the AppRole credentials of a file imported between it and another structured vault import'() {
        given: 'a file with the AppRole credentials'
        Path credentials = tempDir.resolve('vault-between.properties')
        Files.writeString(credentials, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        String uri = "http://localhost:${vaultServer.port}".toString()

        when: 'a static token import, the file and an AppRole import for another path are declared in that order'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                [provider: 'vault', uri: uri, path: 'application', token: MockingVaultAuthController.STATIC_TOKEN,
                 'kv-version': 'V2', 'secret-engine-name': MockingVaultAuthController.ENGINE],
                "file://${credentials.toAbsolutePath()}".toString(),
                [provider: 'vault', uri: uri, path: 'myapp', authentication: 'approle',
                 'kv-version': 'V2', 'secret-engine-name': MockingVaultAuthController.ENGINE]
            ]
        ])

        then: 'the AppRole import logs in with the credentials of the file'
        context.getRequiredProperty('myapp-secret', String) == 'present'
        controller.roleIds == [MockingVaultAuthController.ROLE_ID]

        cleanup:
        context?.close()
    }

    void 'a vault import declared in a file imported by two property sources reads the credentials of each'() {
        given: 'a file declaring the import, and a file with credentials for each source'
        Path declaring = tempDir.resolve('vault-declaring.properties')
        Files.writeString(declaring, "micronaut.config.import=vault://localhost:${vaultServer.port}/application?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}&authentication=approle\n")
        Path lowCredentials = tempDir.resolve('vault-low.properties')
        Files.writeString(lowCredentials, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        Path highCredentials = tempDir.resolve('vault-high.properties')
        Files.writeString(highCredentials, "vault.client.app-role.role-id=${MockingVaultAuthController.OTHER_ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")

        when: 'each source imports its credentials and then the declaring file'
        ApplicationContext context = ApplicationContext.builder()
            .propertySources(
                PropertySource.of('low', ['micronaut.config.import': ["file://${lowCredentials.toAbsolutePath()}".toString(), "file://${declaring.toAbsolutePath()}".toString()]], 100),
                PropertySource.of('high', ['micronaut.config.import': ["file://${highCredentials.toAbsolutePath()}".toString(), "file://${declaring.toAbsolutePath()}".toString()]], 300))
            .start()

        then: 'Core resolves the import for each source, and each login uses the credentials of that source'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        controller.roleIds == [MockingVaultAuthController.ROLE_ID, MockingVaultAuthController.OTHER_ROLE_ID]

        cleanup:
        context?.close()
    }

    void 'a repeated optional vault import does not read the AppRole credentials of a file declared after it'() {
        given: 'a file with the AppRole credentials, and one with other credentials'
        Path before = tempDir.resolve('vault-repeated-before.properties')
        Files.writeString(before, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        Path after = tempDir.resolve('vault-repeated-after.properties')
        Files.writeString(after, "vault.client.app-role.role-id=${MockingVaultAuthController.OTHER_ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        String missing = ("optional:vault://localhost:${vaultServer.port}/missing?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}" +
            "&authentication=approle").toString()

        when: 'an optional import of a missing path is declared twice, between the two files'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "file://${before.toAbsolutePath()}".toString(),
                missing,
                missing,
                "file://${after.toAbsolutePath()}".toString()
            ]
        ])

        then: 'Core resolves the declaration again, and both logins use the credentials of the file before it'
        context.getRequiredProperty('vault.client.app-role.role-id', String) == MockingVaultAuthController.OTHER_ROLE_ID
        !controller.roleIds.isEmpty()
        controller.roleIds.every { it == MockingVaultAuthController.ROLE_ID }

        cleanup:
        context?.close()
    }

    void 'structured vault imports that differ only in a declared field do not read the AppRole credentials of a later file: #description'() {
        given: 'a file with the AppRole credentials, and one with other credentials'
        Path before = tempDir.resolve('vault-retry-before.properties')
        Files.writeString(before, "vault.client.app-role.role-id=${MockingVaultAuthController.ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        Path after = tempDir.resolve('vault-retry-after.properties')
        Files.writeString(after, "vault.client.app-role.role-id=${MockingVaultAuthController.OTHER_ROLE_ID}\nvault.client.app-role.secret-id=${MockingVaultAuthController.SECRET_ID}\n")
        Map<String, Object> approle = [provider: 'vault', uri: "http://localhost:${vaultServer.port}".toString(), path: 'application',
                                       authentication: 'approle', 'kv-version': 'V2', 'secret-engine-name': MockingVaultAuthController.ENGINE]

        when: 'two AppRole imports that differ only in one declared field are declared between the two files'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': [
                "file://${before.toAbsolutePath()}".toString(),
                approle + first,
                approle + second,
                "file://${after.toAbsolutePath()}".toString()
            ]
        ])

        then: 'both imports log in with the credentials of the file before them'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        !controller.roleIds.isEmpty()
        controller.roleIds.every { it == MockingVaultAuthController.ROLE_ID }

        cleanup:
        context?.close()

        where:
        description                         | first                  | second
        'different retry attempts'          | ['retry-attempts': 1] | ['retry-attempts': 2]
        'the default omitted and then given' | [:]                    | ['retry-attempts': 3]
        'the provider spelled differently'   | [:]                    | [provider: 'VAULT']
    }

    void 'a token vault import ignores AppRole credentials that reference unset variables'() {
        when: 'the application configures AppRole credentials from variables that are not set'
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import'        : ("vault://localhost:${vaultServer.port}/application?token=${MockingVaultAuthController.STATIC_TOKEN}" +
                "&kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}").toString(),
            'vault.client.app-role.role-id'  : '${UNSET_VAULT_ROLE_ID_FOR_TEST}',
            'vault.client.app-role.secret-id': '${UNSET_VAULT_SECRET_ID_FOR_TEST}'
        ])

        then: 'the import logs in with its static token'
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-static-token'
        controller.logins.get() == 0

        cleanup:
        context?.close()
    }

    void 'vault import declarations reject AppRole credentials without showing them'() {
        when:
        def importer = new VaultPropertySourceImporter()
        if (structured) {
            importer.newImportDeclaration(ConvertibleValues.of([uri: 'http://localhost:8200', path: 'application', (option): 's3cr3t-value']), null)
        } else {
            importer.newImportDeclaration(ConnectionString.parse("vault://localhost:8200/application?authentication=approle&$option=s3cr3t-value"), null)
        }

        then:
        ConfigurationException e = thrown()
        e.message.contains("vault.client.app-role.$option")
        !e.message.contains('s3cr3t-value')

        where:
        option      | structured
        'role-id'   | false
        'secret-id' | false
        'role-id'   | true
        'secret-id' | true
    }

    void 'vault import URIs select HTTPS with the secure option'() {
        when:
        def declaration = new VaultPropertySourceImporter().newImportDeclaration(ConnectionString.parse("vault://vault.example.com:8443/application?secure=${secure}"), null)

        then:
        declaration.properties()['vault.client.uri'] == uri
        !declaration.properties().containsKey('vault.client.import.secure')

        where:
        secure  | uri
        'true'  | 'https://vault.example.com:8443'
        'TRUE'  | 'https://vault.example.com:8443'
        'false' | 'http://vault.example.com:8443'
    }

    void 'vault import URIs reject a malformed secure option'() {
        when:
        new VaultPropertySourceImporter().newImportDeclaration(ConnectionString.parse('vault://vault.example.com:8443/application?secure=ture'), null)

        then:
        ConfigurationException e = thrown()
        e.message.contains("option ['secure'] must be true or false, but was: ture")
    }

    void 'the client token of a login response is not part of its string representation'() {
        given:
        def response = new VaultLoginResponse(new VaultLoginResponse.Auth('s.secret-client-token', 3600, true, ['default']))

        expect:
        !response.toString().contains('s.secret-client-token')
        !response.auth().toString().contains('s.secret-client-token')
        response.toString().contains('leaseDuration=3600')
    }

    void 'structured vault import declarations accept authentication options'() {
        when:
        def declaration = new VaultPropertySourceImporter().newImportDeclaration(ConvertibleValues.of([
            uri                         : 'http://localhost:8200',
            path                        : 'application',
            authentication              : 'kubernetes',
            'app-role-path'             : 'custom-approle',
            'kubernetes-role'           : 'k8s-role',
            'kubernetes-path'           : 'k8s/cluster-a',
            'service-account-token-file': '/tmp/token'
        ]), null)

        then:
        declaration.properties() == [
            'vault.client.uri'                                  : 'http://localhost:8200',
            'vault.client.authentication'                       : 'kubernetes',
            'vault.client.app-role.path'                        : 'custom-approle',
            'vault.client.kubernetes.role'                      : 'k8s-role',
            'vault.client.kubernetes.path'                      : 'k8s/cluster-a',
            'vault.client.kubernetes.service-account-token-file': '/tmp/token'
        ]
    }

    private Map<String, Object> legacyConfig() {
        [
            'micronaut.application.name'     : 'myapp',
            'micronaut.config-client.enabled': true,
            'vault.client.config.enabled'    : true,
            'vault.client.kv-version'        : 'V2',
            'vault.client.secret-engine-name': MockingVaultAuthController.ENGINE,
            'vault.client.uri'               : vaultServer.URL.toString()
        ]
    }

    private Path writeJwt() {
        Path jwtFile = tempDir.resolve('token')
        Files.writeString(jwtFile, MockingVaultAuthController.KUBERNETES_JWT + '\n')
        jwtFile
    }
}
