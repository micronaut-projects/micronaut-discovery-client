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
package io.micronaut.discovery.eureka.databind;

import io.micronaut.discovery.eureka.client.v2.AmazonInfo;
import io.micronaut.discovery.eureka.client.v2.ApplicationInfo;
import io.micronaut.discovery.eureka.client.v2.InstanceInfo;
import io.micronaut.discovery.eureka.client.v2.MyDataCenterInfo;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that Jackson Databind callers with root value wrapping enabled keep the root names of the Eureka model.
 */
@MicronautTest(startApplication = false)
@SuppressWarnings("java:S5960")
class EurekaRootNameTest {

    /**
     * An Amazon instance as written before 5.3.0 by a mapper with root value wrapping enabled.
     */
    private static final String INSTANCE_WRITTEN_BEFORE_53 = """
        {
          "instance": {
            "instanceId": "i-0123456789",
            "hostName": "ec2-1-2-3-4.compute-1.amazonaws.com",
            "app": "MODULE2",
            "ipAddr": "10.0.0.1",
            "status": "UP",
            "port": {"$": 8080, "@enabled": true},
            "securePort": {"$": 0, "@enabled": false},
            "countryId": 1,
            "dataCenterInfo": {
              "@class": "io.micronaut.discovery.eureka.client.v2.AmazonInfo",
              "name": "Amazon",
              "metadata": {"instance-id": "i-0123456789", "availability-zone": "us-east-1a"}
            },
            "metadata": {"zone": "z1"},
            "vipAddress": "module2",
            "secureVipAddress": "module2"
          }
        }
        """;

    /**
     * An application with one instance as written before 5.3.0 by a mapper with root value wrapping enabled.
     */
    private static final String APPLICATION_WRITTEN_BEFORE_53 = """
        {
          "application": {
            "name": "MODULE2",
            "instances": [
              {
                "instanceId": "i-0123456789",
                "hostName": "localhost",
                "app": "MODULE2",
                "ipAddr": "10.0.0.1",
                "status": "UP",
                "port": {"$": 8080, "@enabled": true},
                "dataCenterInfo": {
                  "@class": "com.netflix.appinfo.InstanceInfo$DefaultDataCenterInfo",
                  "name": "MyOwn"
                }
              }
            ]
          }
        }
        """;

    @Inject
    ObjectMapper objectMapper;

    @Test
    void readsAnApplicationWrappedBefore53() {
        ApplicationInfo application = objectMapper.readerFor(ApplicationInfo.class)
            .with(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .readValue(APPLICATION_WRITTEN_BEFORE_53);

        assertEquals("MODULE2", application.getName());
        assertEquals(1, application.getInstances().size());
        assertEquals("i-0123456789", application.getInstances().get(0).getId());
        assertEquals(8080, application.getInstances().get(0).getPort());
    }

    @Test
    void readsAnUnknownDataCenterTypeAsTheDefaultDataCenterInfoWithoutLoadingIt() {
        String instanceJson = INSTANCE_WRITTEN_BEFORE_53.replace(
            "io.micronaut.discovery.eureka.client.v2.AmazonInfo", NotLoaded.class.getName());

        InstanceInfo instance = objectMapper.readerFor(InstanceInfo.class)
            .with(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .readValue(instanceJson);

        assertInstanceOf(MyDataCenterInfo.class, instance.getDataCenterInfo());
        assertFalse(Holder.FLAG.get(), "the type id must not be resolved as a class");
    }

    /**
     * Records its initialization, so that the test can check that a type id is not loaded as a class.
     */
    static final class NotLoaded {
        static {
            Holder.FLAG.set(true);
        }
    }

    /**
     * Holds the flag outside of {@link NotLoaded}, so that reading it does not initialize that class.
     */
    static final class Holder {
        static final AtomicBoolean FLAG = new AtomicBoolean();
    }

    @Test
    void readsAnInstanceWrappedBefore53() {
        InstanceInfo instance = objectMapper.readerFor(InstanceInfo.class)
            .with(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .readValue(INSTANCE_WRITTEN_BEFORE_53);

        assertEquals("i-0123456789", instance.getId());
        assertEquals(8080, instance.getPort());
        assertEquals("z1", instance.getMetadata().get("zone"));
        AmazonInfo amazonInfo = assertInstanceOf(AmazonInfo.class, instance.getDataCenterInfo());
        assertEquals("us-east-1a", amazonInfo.get(AmazonInfo.MetaDataKey.availabilityZone));
    }

    @Test
    void aMapperFindingModulesReadsAnInstanceWrappedBefore53() {
        ObjectMapper mapper = JsonMapper.builder().findAndAddModules().build();

        InstanceInfo instance = mapper.readerFor(InstanceInfo.class)
            .with(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .readValue(INSTANCE_WRITTEN_BEFORE_53);

        assertEquals("i-0123456789", instance.getId());
        assertInstanceOf(AmazonInfo.class, instance.getDataCenterInfo());
    }

    @Test
    void wrapsAnInstanceInTheInstanceMember() {
        InstanceInfo instance = new InstanceInfo("localhost", 8080, "127.0.0.1", "test-app", "localhost:test-app:8080");

        String json = objectMapper.writerFor(InstanceInfo.class)
            .with(SerializationFeature.WRAP_ROOT_VALUE)
            .writeValueAsString(instance);

        JsonNode root = objectMapper.readTree(json);
        assertEquals(1, root.size());
        assertTrue(root.has("instance"));
        InstanceInfo copy = objectMapper.readerFor(InstanceInfo.class)
            .with(DeserializationFeature.UNWRAP_ROOT_VALUE)
            .readValue(json);
        assertEquals("localhost:test-app:8080", copy.getInstanceId());
    }
}
