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
package io.micronaut.discovery.consul.imports

import io.micronaut.context.ApplicationContext
import io.micronaut.context.exceptions.ConfigurationException
import io.micronaut.discovery.consul.client.v1.ConsulClient
import io.micronaut.discovery.consul.client.v1.KeyValue
import io.micronaut.discovery.imports.RemoteConfigImportOptionBinder
import io.micronaut.http.HttpResponse
import io.micronaut.http.client.exceptions.HttpClientResponseException
import reactor.core.publisher.Flux
import spock.lang.Specification

import java.util.Base64

class ConsulImportSupportSpec extends Specification {

    private final ConsulImportSupport support = new ConsulImportSupport()
    private final ApplicationContext context = Mock()
    private final ConsulClient consulClient = Mock()

    void 'load throws for unsupported format'() {
        given:
        context.getBean(ConsulClient) >> consulClient
        consulClient.readValues('/config/application', null, null, null) >> Flux.just([keyValue('/config/application', '{"message":"hello"}')])

        when:
        support.load(context, '/config/application', 'toml', null, false)

        then:
        ConfigurationException e = thrown()
        e.message == 'Unsupported consul import format: toml'
    }

    void 'load file format skips entries without supported extension'() {
        given:
        context.getBean(ConsulClient) >> consulClient
        consulClient.readValues('/config/application', null, null, null) >> Flux.just([
            keyValue('config/noextension', 'ignored'),
            keyValue('config/notes.txt', 'ignored')
        ])

        when:
        Map<String, Object> result = support.load(context, '/config/application', RemoteConfigImportOptionBinder.FORMAT_FILE, null, false)

        then:
        result.isEmpty()
    }

    void 'a path the client answers with an empty result fails a required import and skips an optional one'() {
        given: 'the Micronaut Reactor HTTP client completes empty when Consul answers 404'
        context.getBean(ConsulClient) >> consulClient
        consulClient.readValues('/config/missing', null, null, null) >> Flux.empty()

        expect:
        support.load(context, '/config/missing', RemoteConfigImportOptionBinder.FORMAT_NATIVE, null, true).isEmpty()

        when:
        support.load(context, '/config/missing', RemoteConfigImportOptionBinder.FORMAT_NATIVE, null, false)

        then:
        ConfigurationException e = thrown()
        e.message == 'No Consul key-value pairs found at path [/config/missing]'
    }

    void 'an import fails on #description'() {
        given:
        context.getBean(ConsulClient) >> consulClient
        consulClient.readValues('/config/application', null, null, null) >> Flux.error(error)

        when:
        support.load(context, '/config/application', RemoteConfigImportOptionBinder.FORMAT_NATIVE, null, optional)

        then:
        HttpClientResponseException e = thrown()
        e.is(error)

        where:
        description                       | optional | error
        'a 404 when it is required'       | false    | new HttpClientResponseException('Not Found', HttpResponse.notFound())
        'a server error when optional'    | true     | new HttpClientResponseException('Internal Server Error', HttpResponse.serverError())
    }

    void 'a 404 of an optional import is skipped'() {
        given:
        context.getBean(ConsulClient) >> consulClient
        consulClient.readValues('/config/application', null, null, null) >> Flux.error(new HttpClientResponseException('Not Found', HttpResponse.notFound()))

        expect:
        support.load(context, '/config/application', RemoteConfigImportOptionBinder.FORMAT_NATIVE, null, true).isEmpty()
    }

    void 'resolveWatchPath only returns path for native non-empty imports'() {
        expect:
        support.resolveWatchPath('/config/application', format, importedValues) == expected

        where:
        format                                         | importedValues     || expected
        RemoteConfigImportOptionBinder.FORMAT_NATIVE   | [message: 'hello'] || Optional.of('/config/application')
        RemoteConfigImportOptionBinder.FORMAT_JSON     | [message: 'hello'] || Optional.empty()
        RemoteConfigImportOptionBinder.FORMAT_NATIVE   | [:]                || Optional.empty()
    }

    private KeyValue keyValue(String key, String value) {
        Stub(KeyValue) {
            getKey() >> key
            getValue() >> Base64.encoder.encodeToString(value.bytes)
        }
    }
}
