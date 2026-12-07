/*
 * Copyright 2017-2020 original authors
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

import org.jspecify.annotations.Nullable;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Get;
import io.micronaut.http.annotation.Put;
import io.micronaut.http.annotation.QueryValue;
import io.micronaut.retry.annotation.Retryable;
import jakarta.validation.constraints.NotNull;
import org.reactivestreams.Publisher;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * API operations for Consul.
 *
 * @author graemerocher
 * @since 1.0
 */
public interface ConsulOperations {

    /**
     * Writes a value for the given key to Consul.
     *
     * @param key   The key
     * @param value The value as a String
     * @return A {@link Publisher} that emits a boolean if the operation succeeded
     */
    @Put(value = "/kv/{+key}", processes = MediaType.TEXT_PLAIN, single = true)
    Publisher<Boolean> putValue(String key, @Body String value);

    /**
     * Reads a Key from Consul. See https://www.consul.io/api/kv.html.
     *
     * @param key The key to read
     * @return A {@link Publisher} that emits a list of {@link KeyValue}
     */
    @Get(uri = "/kv/{+key}?recurse", single = true)
    Publisher<List<KeyValue>> readValues(String key);

    /**
     * Reads a Key from Consul. See https://www.consul.io/api/kv.html.
     *
     * @param key        The key
     * @param datacenter The data center
     * @param raw        Whether the value should be raw without encoding or metadata
     * @param separator  The separator to use
     * @return A {@link Publisher} that emits a list of {@link KeyValue}
     */
    @Get(uri = "/kv/{+key}?recurse=true{&dc}{&raw}{&separator}", single = true)
    @Retryable(
        attempts = AbstractConsulClient.EXPR_CONSUL_CONFIG_RETRY_COUNT,
        delay = AbstractConsulClient.EXPR_CONSUL_CONFIG_RETRY_DELAY
    )
    Publisher<List<KeyValue>> readValues(
        String key,
        @Nullable @QueryValue("dc") String datacenter,
        @Nullable Boolean raw,
        @Nullable String separator);

    /**
     * Pass the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @param note    An optional note
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    @Put("/agent/check/pass/{checkId}{?note}")
    @Retryable(
            attempts = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_COUNT,
            delay = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_DELAY
    )
    Publisher<HttpStatus> pass(String checkId, @Nullable String note);

    /**
     * Warn the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @param note    An optional note
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    @Put("/agent/check/warn/{checkId}{?note}")
    Publisher<HttpStatus> warn(String checkId, @Nullable String note);

    /**
     * Fail the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @param note    An optional note
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    @Put("/agent/check/fail/{checkId}{?note}")
    @Retryable(
            attempts = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_COUNT,
            delay = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_DELAY
    )
    Publisher<HttpStatus> fail(String checkId, @Nullable String note);

    /**
     * @return The current leader address
     */
    @Get(uri = "/status/leader", single = true)
    @Retryable
    Publisher<String> status();

    /**
     * Register a new {@link ConsulCatalogEntry}. See https://www.consul.io/api/catalog.html.
     *
     * @param entry The entry to register
     * @return A {@link Publisher} that emits a boolean true if the operation was successful
     */
    @Put(uri = "/catalog/register", single = true)
    Publisher<Boolean> register(@NotNull @Body ConsulCatalogEntry entry);

    /**
     * Register a new {@link ConsulCatalogEntry}. See https://www.consul.io/api/catalog.html.
     *
     * @param entry The entry to register
     * @return A {@link Publisher} that emits a boolean true if the operation was successful
     */
    @Put(uri = "/catalog/deregister", single = true)
    Publisher<Boolean> deregister(@NotNull @Body ConsulCatalogEntry entry);

    /**
     * Register a new {@link ConsulCatalogEntry}. See https://www.consul.io/api/catalog.html.
     *
     * @param entry The entry to register
     * @return A {@link Publisher} that emits a boolean true if the operation was successful
     */
    @Put("/agent/service/register")
    @Retryable(
        attempts = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_COUNT,
        delay = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_DELAY
    )
    Publisher<HttpStatus> register(@NotNull @Body ConsulNewServiceEntry entry);

    /**
     * Deregister a service.
     *
     * @param service The service to register
     * @return A {@link Publisher} that emits a boolean true if the operation was successful
     */
    @Put("/agent/service/deregister/{service}")
    @Retryable(
        attempts = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_COUNT,
        delay = AbstractConsulClient.CONSUL_REGISTRATION_RETRY_DELAY
    )
    Publisher<HttpStatus> deregister(@NotNull String service);

    /**
     * Find every registered services.
     *
     * @return The {@link ConsulServiceEntry} instances
     */
    @Get(uri = "/agent/services", single = true)
    Publisher<Map<String, ConsulServiceEntry>> findServices();

    /**
     * Returns the members the agent sees in the cluster gossip pool.
     *
     * @return the {@link MemberEntry} instances
     */
    @Get(uri = "/agent/members", single = true)
    Publisher<List<MemberEntry>> getMembers();

    /**
     * Returns the configuration and member information of the local agent.
     *
     * @return the {@link LocalAgentConfiguration} instance
     */
    @Get(uri = "/agent/self", single = true)
    Publisher<LocalAgentConfiguration> getSelf();

    /**
     * find healthy services that are passing health checks.
     *
     * @param service The service
     * @param passing The passing parameter
     * @param tag     The tag
     * @param dc      The dc
     * @return The {@link ConsulHealthEntry} instances
     */
    @Get(uri = "/health/service/{service}{?passing,tag,dc}", single = true)
    Publisher<List<ConsulHealthEntry>> findHealthyServices(
        @NotNull String service,
        @Nullable Boolean passing,
        @Nullable String tag,
        @Nullable String dc);

    /**
     * Gets all the registered nodes.
     *
     * @return All the nodes
     */
    @Get(uri = "/catalog/nodes", single = true)
    Publisher<List<ConsulCatalogEntry>> getNodes();

    /**
     * Gets all the nodes for the given data center.
     *
     * @param datacenter The data center
     * @return A publisher that emits the nodes
     */
    @Get(uri = "/catalog/nodes?dc={datacenter}", single = true)
    Publisher<List<ConsulCatalogEntry>> getNodes(@NotNull String datacenter);

    /**
     * Gets all the service names and optional tags.
     *
     * @return A Map where the keys are service names and the values are service tags
     */
    @Get(uri = "/catalog/services", single = true)
    Publisher<Map<String, List<String>>> getServiceNames();

    /**
     * Pass the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    default Publisher<HttpStatus> pass(String checkId) {
        return pass(checkId, null);
    }

    /**
     * Warn the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    default Publisher<HttpStatus> warn(String checkId) {
        return warn(checkId, null);
    }

    /**
     * Fail the TTL check. See https://www.consul.io/api/agent/check.html.
     *
     * @param checkId The check ID
     * @return An {@link HttpStatus} of {@link HttpStatus#OK} if all is well
     */
    default Publisher<HttpStatus> fail(String checkId) {
        return fail(checkId, null);
    }

    /**
     * Gets service health information. Defaults to return both non-healthy and healthy services.
     *
     * @param service The service
     * @return The {@link ConsulHealthEntry} instances
     */
    default Publisher<List<ConsulHealthEntry>> findHealthyServices(@NotNull String service) {
        return findHealthyServices(service, null, null, null);
    }

    /**
     * Gets service health information, optionally filtered by several tags and a filter expression and read with the
     * given consistency mode. See https://developer.hashicorp.com/consul/api-docs/health#list-service-instances-for-service.
     *
     * <p>The default implementation exists for compatibility with implementations that predate this method: it
     * delegates to {@link #findHealthyServices(String, Boolean, String, String)} with the first tag and keeps only the
     * entries that carry every other tag, ignoring case like Consul. It cannot evaluate filter expressions or make a
     * {@link ConsistencyMode#CONSISTENT} read, and emits an {@link UnsupportedOperationException} when one is requested.
     * A {@link ConsistencyMode#STALE} read is made with the default consistency, which is stronger. The HTTP client created from
     * {@link AbstractConsulClient} sends every argument to Consul.</p>
     *
     * @param service         The service
     * @param passing         Whether only instances passing all health checks should be returned
     * @param tags            The tags every returned instance must have, sent as repeated {@code tag} parameters
     * @param dc              The data center
     * @param filter          A Consul filter expression, sent as the {@code filter} parameter
     * @param consistencyMode The consistency mode of the read
     * @return The {@link ConsulHealthEntry} instances
     * @since 5.3.0
     */
    default Publisher<List<ConsulHealthEntry>> findHealthyServices(
        @NotNull String service,
        @Nullable Boolean passing,
        @Nullable List<String> tags,
        @Nullable String dc,
        @Nullable String filter,
        @Nullable ConsistencyMode consistencyMode) {
        if (filter != null && !filter.isEmpty()) {
            return Publishers.just(new UnsupportedOperationException("Consul filter expressions are not supported by " + getClass().getName()));
        }
        if (consistencyMode == ConsistencyMode.CONSISTENT) {
            return Publishers.just(unsupportedConsistentRead(this));
        }
        if (tags == null || tags.isEmpty()) {
            return findHealthyServices(service, passing, null, dc);
        }
        Publisher<List<ConsulHealthEntry>> entries = findHealthyServices(service, passing, tags.get(0), dc);
        if (tags.size() == 1) {
            return entries;
        }
        Set<String> required = lowerCase(tags);
        return Publishers.map(entries, list -> list.stream()
            .filter(entry -> entry.service() != null && entry.service().tags() != null
                && lowerCase(entry.service().tags()).containsAll(required))
            .toList());
    }

    /**
     * Reads a Key from Consul with the given consistency mode. See https://developer.hashicorp.com/consul/api-docs/kv.
     *
     * <p>The default implementation exists for compatibility with implementations that predate this method: it
     * delegates to {@link #readValues(String, String, Boolean, String)}, which reads with the default consistency. It
     * cannot make a {@link ConsistencyMode#CONSISTENT} read and emits an {@link UnsupportedOperationException} when one is
     * requested; a {@link ConsistencyMode#STALE} read is made with the default consistency, which is stronger. The HTTP
     * client created from {@link AbstractConsulClient} sends the {@code consistent} or {@code stale} flag.</p>
     *
     * @param key             The key
     * @param datacenter      The data center
     * @param raw             Whether the value should be raw without encoding or metadata
     * @param separator       The separator to use
     * @param consistencyMode The consistency mode of the read
     * @return A {@link Publisher} that emits a list of {@link KeyValue}
     * @since 5.3.0
     */
    default Publisher<List<KeyValue>> readValues(
        String key,
        @Nullable String datacenter,
        @Nullable Boolean raw,
        @Nullable String separator,
        @Nullable ConsistencyMode consistencyMode) {
        if (consistencyMode == ConsistencyMode.CONSISTENT) {
            return Publishers.just(unsupportedConsistentRead(this));
        }
        return readValues(key, datacenter, raw, separator);
    }

    private static UnsupportedOperationException unsupportedConsistentRead(ConsulOperations operations) {
        return new UnsupportedOperationException("Consistent Consul reads are not supported by " + operations.getClass().getName());
    }

    private static Set<String> lowerCase(List<String> tags) {
        Set<String> lowerCase = HashSet.newHashSet(tags.size());
        for (String tag : tags) {
            if (tag != null) {
                lowerCase.add(tag.toLowerCase(Locale.ENGLISH));
            }
        }
        return lowerCase;
    }
}
