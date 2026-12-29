package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Property
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@Property(name = "spec.name", value = "HelloClientTest")
@MicronautTest
class HelloClientTest(helloClient: HelloClient, helloService: HelloService):

  @Test
  def theDeclarativeClientResolvesTheHelloWorldService(): Unit =
    assertEquals("Hello World", helloClient.hello())

  @Test
  def theInjectedHttpClientResolvesTheHelloWorldService(): Unit =
    assertEquals("Hello World", helloService.hello())
