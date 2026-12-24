package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Requires
// tag::imports[]
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.consul.discovery.ServiceInstancesChangedEvent
import io.micronaut.runtime.event.annotation.EventListener
import jakarta.inject.Singleton

import scala.jdk.CollectionConverters.*
// end::imports[]

@Requires(property = "spec.name", value = "InventoryInstancesListenerTest")
// tag::class[]
@Singleton
class InventoryInstancesListener:

  @volatile private var instances = List.empty[ServiceInstance]

  @EventListener
  def onChange(event: ServiceInstancesChangedEvent): Unit =
    if event.getServiceId == "inventory" then
      instances = event.getInstances.asScala.toList

  def inventoryInstances: List[ServiceInstance] = instances
// end::class[]
