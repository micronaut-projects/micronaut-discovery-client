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

import io.micronaut.context.annotation.BootstrapContextCompatible;
import io.micronaut.context.annotation.Requires;
import io.micronaut.core.annotation.TypeHint;
import io.micronaut.core.async.publisher.Publishers;
import io.micronaut.core.naming.NameUtils;
import io.micronaut.discovery.ServiceInstance;
import io.micronaut.discovery.consul.ConsulConfiguration;
import io.micronaut.discovery.consul.ConsulServiceInstance;
import io.micronaut.discovery.consul.discovery.ConsulServiceInstanceWatcher;
import io.micronaut.http.client.annotation.Client;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;
import jakarta.inject.Inject;
import org.reactivestreams.Publisher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Abstract implementation of {@link ConsulClient} that also implements {@link io.micronaut.discovery.DiscoveryClient}.
 *
 * @author Graeme Rocher
 * @since 1.0
 */
@SuppressWarnings("unused")
@Client(id = ConsulClient.SERVICE_ID, path = "/v1", configuration = ConsulConfiguration.class)
@Requires(beans = ConsulConfiguration.class)
@TypeHint({ConsulCheck.class})
@BootstrapContextCompatible
public abstract class AbstractConsulClient implements ConsulClient {

    static final String CONSUL_REGISTRATION_RETRY_COUNT = "${" + ConsulConfiguration.ConsulRegistrationConfiguration.PREFIX + ".retry-count:3}";
    static final String CONSUL_REGISTRATION_RETRY_DELAY = "${" + ConsulConfiguration.ConsulRegistrationConfiguration.PREFIX + ".retry-delay:3s}";
    static final String EXPR_CONSUL_CONFIG_RETRY_COUNT = "${" + ConsulConfiguration.ConsulConfigDiscoveryConfiguration.PREFIX + ".retry-count:3}";
    static final String EXPR_CONSUL_CONFIG_RETRY_DELAY = "${" + ConsulConfiguration.ConsulConfigDiscoveryConfiguration.PREFIX + ".retry-delay:1s}";

    private ConsulConfiguration consulConfiguration = new ConsulConfiguration();
    private @Nullable ConsulQueryClient queryClient;
    private @Nullable ConsulServiceInstanceWatcher serviceInstanceWatcher;

    /**
     * @param consulConfiguration The Consul configuration
     */
    @Inject
    public void setConsulConfiguration(ConsulConfiguration consulConfiguration) {
        if (consulConfiguration != null) {
            this.consulConfiguration = consulConfiguration;
        }
    }

    /**
     * Sets the client of the queries that take several tags, a filter expression or a consistency mode. Queries
     * without them still go through the original methods, so that overrides of those keep applying. Without it,
     * for example for a subclass that is not a bean, every query falls back to the original methods, see
     * {@link ConsulOperations#findHealthyServices(String, Boolean, List, String, String, ConsistencyMode)}.
     *
     * @param queryClient The query client
     * @since 5.3.0
     */
    @Inject
    public void setQueryClient(@Nullable ConsulQueryClient queryClient) {
        this.queryClient = queryClient;
    }

    /**
     * @param serviceInstanceWatcher The watcher serving instances when {@code consul.client.discovery.watch.enabled} is set
     */
    @Inject
    void setServiceInstanceWatcher(@Nullable ConsulServiceInstanceWatcher serviceInstanceWatcher) {
        this.serviceInstanceWatcher = serviceInstanceWatcher;
    }

    @Override
    public String getDescription() {
        return ConsulClient.SERVICE_ID;
    }

    @Override
    public Publisher<List<String>> getServiceIds() {
        if (!consulConfiguration.getDiscovery().isEnabled()) {
            return Publishers.just(Collections.emptyList());
        } else {
            return ConsulClient.super.getServiceIds();
        }
    }

    @Override
    public Publisher<List<ServiceInstance>> getInstances(String serviceId) {
        if (!consulConfiguration.getDiscovery().isEnabled()) {
            return Publishers.just(Collections.emptyList());
        }
        serviceId = NameUtils.hyphenate(serviceId);
        if (SERVICE_ID.equals(serviceId)) {
            return Publishers.just(
                Collections.singletonList(ServiceInstance.of(SERVICE_ID, consulConfiguration.getHost(), consulConfiguration.getPort()))
            );
        }
        ConsulServiceInstanceWatcher watcher = serviceInstanceWatcher;
        if (watcher != null) {
            String id = serviceId;
            return watcher.getInstances(id, () -> queryInstances(id));
        }
        return queryInstances(serviceId);
    }

    private Publisher<List<ServiceInstance>> queryInstances(String serviceId) {
        ConsulConfiguration.ConsulDiscoveryConfiguration discovery = consulConfiguration.getDiscovery();
        boolean passing = discovery.isPassing();
        String datacenter = discovery.getDatacenters().get(serviceId);
        List<String> tags = discovery.resolveQueryTags(serviceId);
        String filter = discovery.resolveFilter(serviceId).orElse(null);
        Optional<String> scheme = Optional.ofNullable(discovery.getSchemes().get(serviceId));

        Publisher<List<ConsulHealthEntry>> healthyServicesPublisher = findHealthyServices(
            serviceId, passing, tags, datacenter, filter, discovery.getConsistencyMode());
        return Publishers.map(healthyServicesPublisher, healthEntries -> {
            List<ServiceInstance> serviceInstances = new ArrayList<>();
            for (ConsulHealthEntry healthEntry : healthEntries) {
                serviceInstances.add(new ConsulServiceInstance(healthEntry, scheme.orElse("http")));
            }
            return serviceInstances;
        });
    }

    @Override
    public Publisher<List<ConsulHealthEntry>> findHealthyServices(
        @NotNull String service,
        @Nullable Boolean passing,
        @Nullable List<String> tags,
        @Nullable String dc,
        @Nullable String filter,
        @Nullable ConsistencyMode consistencyMode) {
        ConsulQueryClient client = queryClient;
        boolean legacyQuery = (filter == null || filter.isEmpty())
            && isDefault(consistencyMode)
            && (tags == null || tags.size() <= 1);
        if (client == null || legacyQuery) {
            // a query the original method can express goes through it, so that overrides of it keep applying
            return ConsulClient.super.findHealthyServices(service, passing, tags, dc, filter, consistencyMode);
        }
        return client.queryHealthService(
            service,
            passing,
            tags == null || tags.isEmpty() ? null : tags,
            dc,
            filter == null || filter.isEmpty() ? null : filter,
            ConsistencyMode.consistentFlag(consistencyMode),
            ConsistencyMode.staleFlag(consistencyMode)
        );
    }

    @Override
    public Publisher<List<KeyValue>> readValues(
        String key,
        @Nullable String datacenter,
        @Nullable Boolean raw,
        @Nullable String separator,
        @Nullable ConsistencyMode consistencyMode) {
        ConsulQueryClient client = queryClient;
        if (client == null || isDefault(consistencyMode)) {
            // a read the original method can express goes through it, so that overrides of it keep applying
            return ConsulClient.super.readValues(key, datacenter, raw, separator, consistencyMode);
        }
        return client.queryKeyValues(
            key,
            datacenter,
            raw,
            separator,
            ConsistencyMode.consistentFlag(consistencyMode),
            ConsistencyMode.staleFlag(consistencyMode)
        );
    }

    private static boolean isDefault(@Nullable ConsistencyMode consistencyMode) {
        return consistencyMode == null || consistencyMode == ConsistencyMode.DEFAULT;
    }
}
