import { Requires } from "java:io.micronaut.context.annotation";
// tag::imports[]
import { OneObject } from "java:io.micronaut.context.typescript";
import { ServiceInstance } from "java:io.micronaut.discovery";
import { ServiceInstancesChangedEvent } from "java:io.micronaut.discovery.consul.discovery";
import { EventListener } from "java:io.micronaut.runtime.event.annotation";
import { Singleton } from "java:jakarta.inject";
// end::imports[]

@Requires({ property: "spec.name", value: "InventoryInstancesListenerTest" })
// tag::class[]
@Singleton
@OneObject
export class InventoryInstancesListener {

    private inventoryInstances: ServiceInstance[] = [];

    @EventListener
    onChange(event: ServiceInstancesChangedEvent): void {
        if (event.getServiceId() === "inventory") {
            this.inventoryInstances = [...event.getInstances()];
        }
    }

    getInventoryInstances(): ServiceInstance[] {
        return this.inventoryInstances;
    }
}
// end::class[]
