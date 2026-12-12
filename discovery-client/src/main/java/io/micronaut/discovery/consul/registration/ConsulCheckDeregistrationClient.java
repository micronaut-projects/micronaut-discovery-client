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
package io.micronaut.discovery.consul.registration;

import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Internal;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.consul.client.v1.ConsulClient;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.client.annotation.Client;
import org.reactivestreams.Publisher;

/**
 * Deregisters the checks that a registration of a service no longer includes. Registering a service again with the
 * same ID does not remove the checks the previous registration defined.
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Internal
@Client(id = ConsulClient.SERVICE_ID, path = "/v1", configuration = ConsulConfiguration.class)
@Requires(beans = ConsulConfiguration.class)
public interface ConsulCheckDeregistrationClient {

    /**
     * Deregisters a check from the local agent.
     *
     * @param checkId The check ID
     * @return The status
     */
    @Put("/agent/check/deregister/{checkId}")
    Publisher<HttpStatus> deregisterCheck(String checkId);
}
