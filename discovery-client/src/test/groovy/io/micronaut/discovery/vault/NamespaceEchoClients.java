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
package io.micronaut.discovery.vault;

import io.micronaut.context.annotation.Requires;
import io.micronaut.discovery.vault.config.VaultClientFilterMatcher;
import io.micronaut.discovery.vault.config.VaultNamespaceClientFilter;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.client.annotation.Client;

import java.util.List;

/**
 * Clients of an endpoint that echoes the namespace headers it receives, with and without the Vault filter matcher.
 */
public final class NamespaceEchoClients {

    public static final String SPEC_NAME = "VaultNamespaceSpec";

    private NamespaceEchoClients() {
    }

    /**
     * Echoes every namespace header value of the request.
     */
    @Requires(property = "spec.name", value = SPEC_NAME)
    @Controller("/namespace-echo")
    public static class EchoController {

        @Get
        public List<String> echo(HttpRequest<?> request) {
            return request.getHeaders().getAll(VaultNamespaceClientFilter.NAMESPACE_HEADER);
        }
    }

    /**
     * A custom Vault client that sets a namespace header itself.
     */
    @Requires(property = "spec.name", value = SPEC_NAME)
    @VaultClientFilterMatcher
    @Client("${vault.client.uri}")
    public interface Annotated {

        @Get("/namespace-echo")
        @Header(name = VaultNamespaceClientFilter.NAMESPACE_HEADER, value = "team-other")
        List<String> echo();
    }

    /**
     * A client that does not call Vault.
     */
    @Requires(property = "spec.name", value = SPEC_NAME)
    @Client("${vault.client.uri}")
    public interface Unannotated {

        @Get("/namespace-echo")
        List<String> echo();
    }
}
