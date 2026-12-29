package io.micronaut.discovery.docs

// tag::imports[]
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import jakarta.inject.Singleton
// end::imports[]

// tag::class[]
@Singleton
class HelloService(@Client(id = "hello-world") httpClient: HttpClient):

  def hello(): String =
    httpClient.toBlocking.retrieve("/hello")
// end::class[]
