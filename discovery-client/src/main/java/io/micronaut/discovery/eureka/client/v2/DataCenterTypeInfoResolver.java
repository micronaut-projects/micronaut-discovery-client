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
package io.micronaut.discovery.eureka.client.v2;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DatabindContext;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.impl.ClassNameIdResolver;
import tools.jackson.databind.type.TypeFactory;
import io.micronaut.core.annotation.Introspected;

import java.util.Collections;

/**
 * Forked from original Netflix code.
 *
 * @author Tomasz Bak
 */
@Introspected
class DataCenterTypeInfoResolver extends ClassNameIdResolver {

    /**
     * This phantom class name is kept for backwards compatibility. Internally it is mapped to
     * {@link MyDataCenterInfo} during the deserialization process.
     */
    public static final String MY_DATA_CENTER_INFO_TYPE_MARKER = "com.netflix.appinfo.InstanceInfo$DefaultDataCenterInfo";

    /**
     * The type name used by Eureka for {@link AmazonInfo}.
     */
    public static final String AMAZON_INFO_TYPE = "com.netflix.appinfo.AmazonInfo";

    /**
     * The type name written for {@link AmazonInfo} before 5.3.0, still accepted when reading.
     */
    public static final String LEGACY_AMAZON_INFO_TYPE = "io.micronaut.discovery.eureka.client.v2.AmazonInfo";

    /**
     * Default constructor.
     */
    public DataCenterTypeInfoResolver() {
        super(TypeFactory.createDefaultInstance().constructType(DataCenterInfo.class),
            Collections.emptyList(),
            BasicPolymorphicTypeValidator.builder().allowIfSubType(DataCenterInfo.class).build());
    }

    @Override
    public JavaType typeFromId(DatabindContext context, String id) throws JacksonException {
        if (MY_DATA_CENTER_INFO_TYPE_MARKER.equals(id)) {
            return context.getTypeFactory().constructType(MyDataCenterInfo.class);
        }
        if (AMAZON_INFO_TYPE.equals(id) || LEGACY_AMAZON_INFO_TYPE.equals(id)) {
            return context.getTypeFactory().constructType(AmazonInfo.class);
        }
        // any other id, for example of a data center unknown to this client, is read as the default data center info:
        // the id comes from the response of the Eureka server, so it is never resolved as a class name
        return context.getTypeFactory().constructType(MyDataCenterInfo.class);
    }

    @Override
    public String idFromValue(DatabindContext context, Object value) {
        if (value instanceof AmazonInfo) {
            return AMAZON_INFO_TYPE;
        }
        return MY_DATA_CENTER_INFO_TYPE_MARKER;
    }
}
