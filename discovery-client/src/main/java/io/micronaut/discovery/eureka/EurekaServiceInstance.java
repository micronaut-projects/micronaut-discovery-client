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
package io.micronaut.discovery.eureka;

import io.micronaut.core.convert.value.ConvertibleValues;
import io.micronaut.core.util.StringUtils;
import io.micronaut.discovery.ServiceInstance;
import io.micronaut.discovery.eureka.client.v2.AmazonInfo;
import io.micronaut.discovery.eureka.client.v2.DataCenterInfo;
import io.micronaut.discovery.eureka.client.v2.InstanceInfo;
import io.micronaut.health.HealthStatus;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

/**
 * A {@link ServiceInstance} implementation for Eureka.
 *
 * @author Graeme Rocher
 * @since 1.0
 */
public class EurekaServiceInstance implements ServiceInstance {
    private final InstanceInfo instanceInfo;
    private final URI uri;

    /**
     * @param instanceInfo The instance info
     */
    public EurekaServiceInstance(InstanceInfo instanceInfo) {
        this.instanceInfo = instanceInfo;
        this.uri = createURI(instanceInfo);
    }

    @Override
    public Optional<String> getInstanceId() {
        return Optional.ofNullable(instanceInfo.getInstanceId());
    }

    @Override
    public HealthStatus getHealthStatus() {
        InstanceInfo.@NotNull Status status = instanceInfo.getStatus();
        return switch (status) {
            case UP -> HealthStatus.UP;
            case UNKNOWN -> HealthStatus.UNKNOWN;
            default -> HealthStatus.DOWN;
        };
    }

    /**
     * The availability zone of an instance running on AWS, or else the {@code zone} metadata of the
     * instance, as Spring Cloud Netflix registers it.
     *
     * @return The zone
     */
    @Override
    public Optional<String> getZone() {
        String availabilityZone = availabilityZone();
        if (StringUtils.isNotEmpty(availabilityZone)) {
            return Optional.of(availabilityZone);
        }
        return ServiceInstance.super.getZone();
    }

    /**
     * The {@code region} metadata of the instance, or else, for compatibility, the availability zone of an instance
     * running on AWS.
     *
     * @return The region
     */
    @Override
    public Optional<String> getRegion() {
        Optional<String> region = ServiceInstance.super.getRegion();
        if (region.isPresent()) {
            return region;
        }
        return Optional.ofNullable(availabilityZone()).filter(StringUtils::isNotEmpty);
    }

    @Override
    public Optional<String> getGroup() {
        String asgName = instanceInfo.getAsgName();
        if (StringUtils.isNotEmpty(asgName)) {
            return Optional.of(asgName);
        }
        return ServiceInstance.super.getGroup();
    }

    private @Nullable String availabilityZone() {
        @NotNull DataCenterInfo dataCenterInfo = instanceInfo.getDataCenterInfo();
        if (dataCenterInfo instanceof AmazonInfo amazonInfo) {
            // the metadata of an AmazonInfo read from JSON is null when the entry has none
            Map<String, String> metadata = amazonInfo.getMetadata();
            return metadata != null ? metadata.get(AmazonInfo.MetaDataKey.availabilityZone.getName()) : null;
        }
        return null;
    }

    /**
     * @return The Eureka {@link InstanceInfo}
     */
    public InstanceInfo getInstanceInfo() {
        return instanceInfo;
    }

    @Override
    public String getId() {
        return instanceInfo.getId();
    }

    @Override
    public URI getURI() {
        return this.uri;
    }

    @Override
    public ConvertibleValues<String> getMetadata() {
        return ConvertibleValues.of(instanceInfo.getMetadata());
    }

    private URI createURI(InstanceInfo instanceInfo) {
        int securePort = instanceInfo.getSecurePort();
        if (securePort > 0) {
            int port = instanceInfo.getSecurePort();
            String portStr = port > 0 ? ":" + port : "";
            return URI.create("https://" + instanceInfo.getHostName() + portStr);
        } else {
            int port = instanceInfo.getPort();
            String portStr = port > 0 ? ":" + port : "";
            return URI.create("http://" + instanceInfo.getHostName() + portStr);
        }
    }

    @Override
    public String toString() {
        return instanceInfo.toString();
    }
}
