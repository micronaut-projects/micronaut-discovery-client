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
package io.micronaut.discovery.eureka.suite;

import io.micronaut.context.ApplicationContext;
import io.micronaut.discovery.eureka.client.v2.ApplicationInfo;
import io.micronaut.discovery.eureka.client.v2.EurekaClient;
import io.micronaut.http.client.exceptions.HttpClientException;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks that the client requires the {@code applications}, {@code application} and {@code instance} members of
 * registry responses.
 */
@Timeout(60)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SuppressWarnings("java:S5960") // This is a TCK. Assertions are ok.
class EurekaApplicationsEnvelopeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private EmbeddedServer eurekaServer;
    private ApplicationContext application;
    private EurekaStubServer stub;
    private EurekaClient client;

    @BeforeAll
    void start() {
        eurekaServer = ApplicationContext.run(EmbeddedServer.class, Map.of(EurekaStubServer.ENABLED, true));
        stub = eurekaServer.getApplicationContext().getBean(EurekaStubServer.class);
        application = ApplicationContext.run(Map.of(
            "eureka.client.host", eurekaServer.getHost(),
            "eureka.client.port", eurekaServer.getPort(),
            "eureka.client.registration.enabled", false,
            "micronaut.caches.discovery-client.enabled", false
        ));
        client = application.getBean(EurekaClient.class);
    }

    @AfterAll
    void stop() {
        if (application != null) {
            application.close();
        }
        if (eurekaServer != null) {
            eurekaServer.close();
        }
    }

    @Test
    void aResponseWithoutTheApplicationsMemberFails() {
        stub.setApplicationsBody("{}");

        assertThrows(HttpClientException.class, () -> Mono.from(client.getApplicationInfos()).block(TIMEOUT));
        assertThrows(HttpClientException.class, () -> Mono.from(client.getServiceIds()).block(TIMEOUT));
    }

    @Test
    void aResponseWithoutTheApplicationMemberFails() {
        stub.setApplicationBody("{}");
        try {
            HttpClientException e = assertThrows(HttpClientException.class,
                () -> Mono.from(client.getApplicationInfo("module1")).block(TIMEOUT));
            assertEquals("The Eureka response has no application member", e.getMessage());
            assertThrows(HttpClientException.class, () -> Mono.from(client.getInstances("module1")).block(TIMEOUT));
        } finally {
            stub.setApplicationBody(null);
        }
    }

    @Test
    void aResponseWithoutTheInstanceMemberFails() {
        stub.setInstanceBody("{}");
        try {
            HttpClientException e = assertThrows(HttpClientException.class,
                () -> Mono.from(client.getInstanceInfo("module1", "instance1")).block(TIMEOUT));
            assertEquals("The Eureka response has no instance member", e.getMessage());
        } finally {
            stub.setInstanceBody(null);
        }
    }

    @Test
    void anEmptyRegistryInsideTheApplicationsMemberIsEmpty() {
        stub.setApplicationsBody("{\"applications\":{\"versions__delta\":\"1\",\"apps__hashcode\":\"\"}}");

        List<ApplicationInfo> applications = Mono.from(client.getApplicationInfos()).block(TIMEOUT);

        assertEquals(List.of(), applications);
        assertEquals(List.of(), Mono.from(client.getServiceIds()).block(TIMEOUT));
    }
}
