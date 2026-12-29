package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Property
import io.micronaut.discovery.ServiceInstance
import io.micronaut.discovery.consul.client.v1.ConsulCheck
import io.micronaut.discovery.consul.registration.ConsulCheckCustomizer
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.{assertEquals, assertInstanceOf}
import org.junit.jupiter.api.Test

@Property(name = "spec.name", value = "RedisCheckCustomizerTest")
@MicronautTest(startApplication = false)
class RedisCheckCustomizerTest(customizer: ConsulCheckCustomizer):

  @Test
  def theCustomizerAddsTheRedisCheck(): Unit =
    assertInstanceOf(classOf[RedisCheckCustomizer], customizer)

    val checks = java.util.ArrayList[ConsulCheck]()
    customizer.customize(ServiceInstance.of("my-service", "localhost", 8080), "my-service:8080", checks)

    assertEquals(1, checks.size)
    val check = checks.get(0)
    assertEquals("service:my-service:8080:redis", check.getId)
    assertEquals("redis", check.getName)
    assertEquals("localhost:6379", check.getTcp)
    assertEquals("10s", check.getInterval)
