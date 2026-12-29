import { Requires } from "java:io.micronaut.context.annotation";
// tag::imports[]
import { ServiceInstance } from "java:io.micronaut.discovery";
import { ConsulCheck } from "java:io.micronaut.discovery.consul.client.v1";
import { ConsulCheckCustomizer } from "java:io.micronaut.discovery.consul.registration";
import { Singleton } from "java:jakarta.inject";
import type { JavaList } from "micronaut";
// end::imports[]

@Requires({ property: "spec.name", value: "RedisCheckCustomizerTest" })
// tag::class[]
@Singleton
export class RedisCheckCustomizer implements ConsulCheckCustomizer.Required {

    customize(instance: ServiceInstance, serviceId: string, checks: JavaList<ConsulCheck>): void {
        const check = new ConsulCheck();
        check.setId(`service:${serviceId}:redis`);
        check.setName("redis");
        check.setTcp("localhost:6379");
        check.setInterval("10s");
        checks.add(check);
    }
}
// end::class[]
