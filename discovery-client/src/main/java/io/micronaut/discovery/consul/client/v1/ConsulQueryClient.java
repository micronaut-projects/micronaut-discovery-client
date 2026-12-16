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
package io.micronaut.discovery.consul.client.v1;

import io.micronaut.context.annotation.BootstrapContextCompatible;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.Internal;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.client.annotation.Client;
import io.micronaut.retry.annotation.Retryable;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;

import java.util.List;

/**
 * The Consul queries that take several tags, a filter expression or a consistency mode. They are declared here rather
 * than in {@link AbstractConsulClient}, so that the subclasses of {@link AbstractConsulClient} written for earlier
 * versions do not have to implement them.
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Client(id = ConsulClient.SERVICE_ID, path = "/v1", configuration = ConsulConfiguration.class)
@Requires(beans = ConsulConfiguration.class)
@BootstrapContextCompatible
@Internal
public interface ConsulQueryClient {

    /**
     * Queries the health of the instances of a service.
     *
     * @param service    The service
     * @param passing    Whether only passing instances are returned
     * @param tag        The tags, sent as repeated parameters
     * @param dc         The data center
     * @param filter     The filter expression
     * @param consistent The consistent flag
     * @param stale      The stale flag
     * @return The {@link ConsulHealthEntry} instances
     */
    @Get(uri = "/health/service/{service}{?passing,tag*,dc,filter,consistent,stale}", single = true)
    Publisher<List<ConsulHealthEntry>> queryHealthService(
        @NotNull String service,
        @Nullable Boolean passing,
        @Nullable List<String> tag,
        @Nullable String dc,
        @Nullable String filter,
        @Nullable Boolean consistent,
        @Nullable Boolean stale);

    /**
     * Reads keys recursively.
     *
     * @param key        The key
     * @param dc         The data center
     * @param raw        Whether the value should be raw
     * @param separator  The separator
     * @param consistent The consistent flag
     * @param stale      The stale flag
     * @return The {@link KeyValue} instances
     */
    @Get(uri = "/kv/{+key}?recurse=true{&dc}{&raw}{&separator}{&consistent}{&stale}", single = true)
    @Retryable(
        attempts = AbstractConsulClient.EXPR_CONSUL_CONFIG_RETRY_COUNT,
        delay = AbstractConsulClient.EXPR_CONSUL_CONFIG_RETRY_DELAY
    )
    Publisher<List<KeyValue>> queryKeyValues(
        String key,
        @Nullable String dc,
        @Nullable Boolean raw,
        @Nullable String separator,
        @Nullable Boolean consistent,
        @Nullable Boolean stale);
}
