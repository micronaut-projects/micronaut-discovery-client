import { Property } from "java:io.micronaut.context.annotation";
import { ServiceInstance } from "java:io.micronaut.discovery";
import { ConsulCheck } from "java:io.micronaut.discovery.consul.client.v1";
import { ConsulCheckCustomizer } from "java:io.micronaut.discovery.consul.registration";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { ArrayList } from "java:java.util";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "RedisCheckCustomizerTest" })
@MicronautTest({ startApplication: false })
export class RedisCheckCustomizerTest {

    @Inject private readonly customizer!: ConsulCheckCustomizer;

    @Test
    theCustomizerAddsTheRedisCheck(): void {
        const checks = new ArrayList<ConsulCheck>();
        this.customizer.customize(ServiceInstance.of("my-service", "localhost", 8080), "my-service:8080", checks);

        Assertions.assertEquals(1, checks.size());
        const check = checks.get(0);
        Assertions.assertEquals("service:my-service:8080:redis", check.getId());
        Assertions.assertEquals("redis", check.getName());
        Assertions.assertEquals("localhost:6379", check.getTcp());
        Assertions.assertEquals("10s", check.getInterval());
    }
}
