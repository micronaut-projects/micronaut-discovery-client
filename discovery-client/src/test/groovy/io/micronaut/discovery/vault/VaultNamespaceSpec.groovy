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
import io.micronaut.discovery.vault.config.auth.VaultSharedLogins
import io.micronaut.runtime.server.EmbeddedServer
import spock.lang.AutoCleanup
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.TempDir
import spock.util.environment.RestoreSystemProperties

import java.nio.file.Files
import java.nio.file.Path

@RestoreSystemProperties
class VaultNamespaceSpec extends Specification {

    static final String SPEC_NAME = NamespaceEchoClients.SPEC_NAME

    @Shared
    @AutoCleanup
    EmbeddedServer vaultServer = ApplicationContext.run(EmbeddedServer, [(MockingVaultAuthController.ENABLED): true, 'spec.name': SPEC_NAME])

    @TempDir
    Path tempDir

    MockingVaultAuthController controller

    void setup() {
        System.setProperty(Environment.BOOTSTRAP_CONTEXT_PROPERTY, 'true')
        controller = vaultServer.applicationContext.getBean(MockingVaultAuthController)
        controller.logins.set(0)
        controller.namespaces.clear()
    }

    void 'no namespace header is sent by default'() {
        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.token': MockingVaultAuthController.STATIC_TOKEN
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-static-token'
        !controller.namespaces.isEmpty()
        controller.namespaces.every { it == MockingVaultAuthController.NO_NAMESPACE }

        cleanup:
        context?.close()
    }

    void 'legacy client sends the namespace header on login and secret reads'() {
        given:
        Path jwtFile = tempDir.resolve('token')
        Files.writeString(jwtFile, MockingVaultAuthController.KUBERNETES_JWT)

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.namespace': 'team-a/dev',
            'vault.client.authentication': 'KUBERNETES',
            'vault.client.kubernetes.role': MockingVaultAuthController.KUBERNETES_ROLE,
            'vault.client.kubernetes.service-account-token-file': jwtFile.toString()
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        controller.logins.get() == 1
        controller.namespaces.size() > 1
        controller.namespaces.every { it == 'team-a/dev' }

        cleanup:
        context?.close()
    }

    void 'a Vault login is not shared with a context that logs in to another namespace'() {
        given:
        VaultSharedLogins.clear()
        Map<String, Object> appRole = legacyConfig() + [
            'vault.client.authentication'   : 'approle',
            'vault.client.app-role.role-id' : MockingVaultAuthController.ROLE_ID,
            'vault.client.app-role.secret-id': MockingVaultAuthController.SECRET_ID
        ]

        when:
        ApplicationContext teamA = ApplicationContext.run(appRole + ['vault.client.namespace': 'team-a'])
        ApplicationContext teamB = ApplicationContext.run(appRole + ['vault.client.namespace': 'team-b'])

        then: 'each context logs in to its own namespace'
        teamA.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        teamB.getRequiredProperty('auth-secret', String) == 'loaded-with-approle-client-token'
        controller.logins.get() == 2
        controller.namespaces.toSet() == ['team-a', 'team-b'] as Set

        cleanup:
        teamA?.close()
        teamB?.close()
        VaultSharedLogins.clear()
    }

    void 'a Kubernetes login is not shared with a context that logs in to another namespace with the same role and service account'() {
        given:
        VaultSharedLogins.clear()
        Path jwtFile = tempDir.resolve('shared-token')
        Files.writeString(jwtFile, MockingVaultAuthController.KUBERNETES_JWT)
        Map<String, Object> kubernetes = legacyConfig() + [
            'vault.client.authentication'                        : 'KUBERNETES',
            'vault.client.kubernetes.role'                       : MockingVaultAuthController.KUBERNETES_ROLE,
            'vault.client.kubernetes.service-account-token-file': jwtFile.toString()
        ]

        when:
        ApplicationContext teamA = ApplicationContext.run(kubernetes + ['vault.client.namespace': 'team-a'])
        ApplicationContext teamB = ApplicationContext.run(kubernetes + ['vault.client.namespace': 'team-b'])

        then: 'each context logs in to its own namespace'
        teamA.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        teamB.getRequiredProperty('auth-secret', String) == 'loaded-with-k8s-client-token'
        controller.logins.get() == 2
        controller.namespaces.toSet() == ['team-a', 'team-b'] as Set

        cleanup:
        teamA?.close()
        teamB?.close()
        VaultSharedLogins.clear()
    }

    void 'the namespace header is sent when the Vault URI has a context path'() {
        given: 'a Vault behind a reverse proxy context path'
        EmbeddedServer proxiedVault = ApplicationContext.run(EmbeddedServer, [
            (MockingVaultAuthController.ENABLED): true,
            'micronaut.server.context-path'     : '/vault'
        ])
        MockingVaultAuthController proxiedController = proxiedVault.applicationContext.getBean(MockingVaultAuthController)

        when:
        ApplicationContext context = ApplicationContext.run(legacyConfig() + [
            'vault.client.uri'      : "${proxiedVault.URL}/vault".toString(),
            'vault.client.token'    : MockingVaultAuthController.STATIC_TOKEN,
            'vault.client.namespace': 'team-c'
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-static-token'
        !proxiedController.namespaces.isEmpty()
        proxiedController.namespaces.every { it == 'team-c' }

        cleanup:
        context?.close()
        proxiedVault?.close()
    }

    void 'vault import sends the namespace from the import URI'() {
        when:
        ApplicationContext context = ApplicationContext.run([
            'micronaut.config.import': "vault://${MockingVaultAuthController.STATIC_TOKEN}@localhost:${vaultServer.port}/application" +
                "?kv-version=V2&secret-engine-name=${MockingVaultAuthController.ENGINE}&namespace=team-b"
        ])

        then:
        context.getRequiredProperty('auth-secret', String) == 'loaded-with-static-token'
        !controller.namespaces.isEmpty()
        controller.namespaces.every { it == 'team-b' }

        cleanup:
        context?.close()
    }

    void 'the namespace replaces a namespace header set by an annotated client and is not sent by other clients'() {
        given: 'a namespace configured for the Vault clients'
        ApplicationContext context = ApplicationContext.run([
            'spec.name'             : SPEC_NAME,
            'vault.client.config.enabled': true,
            'vault.client.uri'      : vaultServer.URL.toString(),
            'vault.client.namespace': 'team-a'
        ])

        expect: 'an annotated client that sets the header itself sends a single value, the configured namespace'
        context.getBean(NamespaceEchoClients.Annotated).echo() == ['team-a']

        and: 'a client without the annotation, in the same context, sends no namespace'
        context.getBean(NamespaceEchoClients.Unannotated).echo() == []

        cleanup:
        context?.close()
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
}
