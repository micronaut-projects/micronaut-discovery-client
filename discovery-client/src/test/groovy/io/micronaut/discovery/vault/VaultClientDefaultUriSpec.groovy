package io.micronaut.discovery.vault

import io.micronaut.context.ApplicationContext
import io.micronaut.context.annotation.Requires
import io.micronaut.discovery.vault.config.VaultClientConfiguration
import io.micronaut.discovery.vault.config.v1.VaultConfigHttpClientV1
import io.micronaut.discovery.vault.config.v2.VaultConfigHttpClientV2
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.ClientFilter
import io.micronaut.http.annotation.RequestFilter
import reactor.core.publisher.Mono
import spock.lang.Specification

class VaultClientDefaultUriSpec extends Specification {

    void 'the #kvVersion Vault client sends its requests to the default URI when vault.client.uri is omitted'() {
        given: 'a Vault configuration without a URI, and a filter that answers the requests of the client'
        ApplicationContext context = ApplicationContext.run([
            'spec.name'                    : 'VaultClientDefaultUriSpec',
            'vault.client.config.enabled'  : true,
            'vault.client.config.retry-count': 1,
            'vault.client.token'           : 'token',
            'vault.client.kv-version'      : kvVersion
        ])
        CapturingFilter filter = context.getBean(CapturingFilter)

        expect: 'the client endpoint resolves to the same default as the configuration'
        context.getBean(VaultClientConfiguration).uri == 'http://localhost:8200'
        context.environment.placeholderResolver.resolveRequiredPlaceholders(VaultClientConfiguration.VAULT_CLIENT_CONFIG_ENDPOINT) == 'http://localhost:8200'

        when: 'the empty answer of the filter may fail the decoding, only the request matters'
        try {
            Mono.from(context.getBean(client).readConfigurationValues('token', 'secret', 'application')).block()
        } catch (Exception ignored) {
        }

        then: 'the request is sent to the default endpoint'
        filter.uris.toSet() == [URI.create(expectedUri)] as Set

        cleanup:
        context?.close()

        where:
        kvVersion | client                  | expectedUri
        'V1'      | VaultConfigHttpClientV1 | 'http://localhost:8200/v1/secret/application'
        'V2'      | VaultConfigHttpClientV2 | 'http://localhost:8200/v1/secret/data/application'
    }

    @ClientFilter('/**')
    @Requires(property = 'spec.name', value = 'VaultClientDefaultUriSpec')
    static class CapturingFilter {

        final List<URI> uris = Collections.synchronizedList([])

        @RequestFilter
        HttpResponse<?> capture(HttpRequest<?> request) {
            uris << request.uri
            // answers without reaching a Vault server, which may or may not run on the default port
            HttpResponse.ok()
        }
    }
}
