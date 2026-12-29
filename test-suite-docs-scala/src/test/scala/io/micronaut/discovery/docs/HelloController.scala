package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Requires
import io.micronaut.http.annotation.{Controller, Get}

/** The `hello-world` service the examples discover. */
@Requires(property = "spec.name", value = "HelloClientTest")
@Controller("/hello")
class HelloController:

  @Get
  def index(): String = "Hello World"
