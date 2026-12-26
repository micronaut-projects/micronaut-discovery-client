package io.micronaut.discovery.docs

// tag::imports[]
import io.micronaut.http.annotation.Get
import io.micronaut.http.client.annotation.Client
// end::imports[]

// tag::class[]
@Client(id = "hello-world")
trait HelloClient:

  @Get("/hello")
  def hello(): String
// end::class[]
