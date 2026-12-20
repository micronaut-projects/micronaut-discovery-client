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
package io.micronaut.discovery.eureka.client.v2;

import com.fasterxml.jackson.annotation.JsonRootName;
import io.micronaut.context.annotation.Requires;
import jakarta.inject.Singleton;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.module.SimpleModule;

/**
 * Gives the Eureka model the root names that Jackson Databind uses when root value wrapping is enabled:
 * {@code instance}, {@code application}, {@code leaseInfo} and {@code dataCenterInfo}. Documents written before 5.3.0
 * by a mapper with {@code WRAP_ROOT_VALUE} enabled are therefore read back by a mapper with {@code UNWRAP_ROOT_VALUE}.
 *
 * <p>The names are not declared on the model with {@link JsonRootName} because Micronaut Serialization would then
 * always wrap the model. The module is registered with the Micronaut object mapper, and with mappers that find modules
 * through the service loader.</p>
 *
 * @author graemerocher
 * @since 5.3.0
 */
@Singleton
@Requires(classes = JacksonModule.class)
public final class EurekaRootNameModule extends SimpleModule {

    /**
     * Creates the module.
     */
    public EurekaRootNameModule() {
        super(EurekaRootNameModule.class.getName());
        setMixInAnnotation(InstanceInfo.class, InstanceInfoRootName.class);
        setMixInAnnotation(ApplicationInfo.class, ApplicationInfoRootName.class);
        setMixInAnnotation(LeaseInfo.class, LeaseInfoRootName.class);
        setMixInAnnotation(DataCenterInfo.class, DataCenterInfoRootName.class);
    }

    @JsonRootName("instance")
    private interface InstanceInfoRootName {
    }

    @JsonRootName("application")
    private interface ApplicationInfoRootName {
    }

    @JsonRootName("leaseInfo")
    private interface LeaseInfoRootName {
    }

    @JsonRootName("dataCenterInfo")
    private interface DataCenterInfoRootName {
    }
}
