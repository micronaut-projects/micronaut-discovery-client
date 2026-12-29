import { Property } from "java:io.micronaut.context.annotation";
import { ApplicationEventPublisher } from "java:io.micronaut.context.event";
import { ServiceInstance } from "java:io.micronaut.discovery";
import { ServiceInstancesChangedEvent } from "java:io.micronaut.discovery.consul.discovery";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { List } from "java:java.util";
import { Assertions, Test } from "java:org.junit.jupiter.api";
import { InventoryInstancesListener } from "./InventoryInstancesListener";

@Property({ name: "spec.name", value: "InventoryInstancesListenerTest" })
@MicronautTest
export class InventoryInstancesListenerTest {

    @Inject private readonly listener!: InventoryInstancesListener;

    @Inject private readonly eventPublisher!: ApplicationEventPublisher<ServiceInstancesChangedEvent>;

    @Test
    theListenerKeepsTheCurrentInstancesOfTheInventoryService(): void {
        const billing = ServiceInstance.of("billing", "localhost", 8082);
        const inventory = ServiceInstance.of("inventory", "localhost", 8081);

        this.eventPublisher.publishEvent(new ServiceInstancesChangedEvent("billing", List.of(), List.of(billing)));
        this.assertInstances("");

        this.eventPublisher.publishEvent(new ServiceInstancesChangedEvent("inventory", List.of(), List.of(inventory)));
        this.assertInstances("inventory:8081");

        this.eventPublisher.publishEvent(new ServiceInstancesChangedEvent("inventory", List.of(inventory), List.of()));
        this.assertInstances("");
    }

    private assertInstances(expected: string): void {
        Assertions.assertEquals(expected, this.listener.getInventoryInstances().map(instance => `${instance.getId()}:${instance.getPort()}`).join());
    }
}
