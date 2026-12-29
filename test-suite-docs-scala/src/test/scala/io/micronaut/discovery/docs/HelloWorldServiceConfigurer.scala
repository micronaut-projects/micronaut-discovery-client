package io.micronaut.discovery.docs

import io.micronaut.context.{ApplicationContextBuilder, ApplicationContextConfigurer}
import io.micronaut.context.annotation.ContextConfigurer
import io.micronaut.core.io.socket.SocketUtils

/**
 * Binds the embedded server to a free port and registers that port as the fixed URL of the `hello-world` service, so
 * the examples resolve the service without a Consul agent.
 */
@ContextConfigurer
class HelloWorldServiceConfigurer extends ApplicationContextConfigurer:

  override def configure(builder: ApplicationContextBuilder): Unit =
    val port = SocketUtils.findAvailableTcpPort()
    builder.properties(java.util.Map.of[String, Object](
      "micronaut.server.port", Int.box(port),
      "micronaut.http.services.hello-world.url", s"http://localhost:$port"
    ))
