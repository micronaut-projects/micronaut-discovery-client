package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Property
import io.micronaut.context.event.ApplicationEventPublisher
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.consul.discovery.ServiceInstancesChangedEvent
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.{assertEquals, assertTrue}
import org.junit.jupiter.api.Test

import java.util.List as JList

@Property(name = "spec.name", value = "InventoryInstancesListenerTest")
@MicronautTest
class InventoryInstancesListenerTest(
  listener: InventoryInstancesListener,
  eventPublisher: ApplicationEventPublisher[ServiceInstancesChangedEvent]
):

  @Test
  def theListenerKeepsTheCurrentInstancesOfTheInventoryService(): Unit =
    val billing = ServiceInstance.of("billing", "localhost", 8082)
    val inventory = ServiceInstance.of("inventory", "localhost", 8081)

    eventPublisher.publishEvent(ServiceInstancesChangedEvent("billing", JList.of(), JList.of(billing)))
    assertTrue(listener.inventoryInstances.isEmpty)

    eventPublisher.publishEvent(ServiceInstancesChangedEvent("inventory", JList.of(), JList.of(inventory)))
    assertEquals(List(inventory), listener.inventoryInstances)

    eventPublisher.publishEvent(ServiceInstancesChangedEvent("inventory", JList.of(inventory), JList.of()))
    assertTrue(listener.inventoryInstances.isEmpty)
