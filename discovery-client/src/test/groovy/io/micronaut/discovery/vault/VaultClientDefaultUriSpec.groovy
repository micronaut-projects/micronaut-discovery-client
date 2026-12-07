package io.micronaut.discovery.vault

import io.micronaut.context.ApplicationContext
import io.micronaut.discovery.vault.config.VaultClientConfiguration
import io.micronaut.discovery.vault.config.v1.VaultConfigHttpClientV1
import io.micronaut.discovery.vault.config.v2.VaultConfigHttpClientV2
import reactor.core.publisher.Mono
import spock.lang.Specification

class VaultClientDefaultUriSpec extends Specification {

    void 'the #kvVersion Vault client sends its requests to the default URI when vault.client.uri is omitted'() {
        given: 'a Vault configuration without a URI'
        ApplicationContext context = ApplicationContext.run([
            'vault.client.config.enabled': true,
            'vault.client.config.retry-count': 0,
            'vault.client.token': 'token',
            'vault.client.kv-version': kvVersion
        ])

        expect: 'the client endpoint resolves to the same default as the configuration'
        context.getBean(VaultClientConfiguration).uri == 'http://localhost:8200'
        context.environment.placeholderResolver.resolveRequiredPlaceholders(VaultClientConfiguration.VAULT_CLIENT_CONFIG_ENDPOINT) == 'http://localhost:8200'

        when:
        Mono.from(context.getBean(client).readConfigurationValues('token', 'secret', 'application')).block()

        then: 'the request is sent, it does not fail on an unresolved endpoint'
        Throwable e = thrown()
        !causes(e).any { it.message?.contains('vault.client.uri') }

        cleanup:
        context?.close()

        where:
        kvVersion | client
        'V1'      | VaultConfigHttpClientV1
        'V2'      | VaultConfigHttpClientV2
    }

    private static List<Throwable> causes(Throwable e) {
        List<Throwable> causes = []
        while (e != null && !causes.contains(e)) {
            causes << e
            e = e.cause
        }
        causes
    }
}
