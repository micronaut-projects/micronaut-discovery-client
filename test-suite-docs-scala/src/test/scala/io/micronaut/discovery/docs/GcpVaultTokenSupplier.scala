package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Requires
// tag::imports[]
import io.micronaut.context.annotation.{BootstrapContextCompatible, Value}
import io.micronaut.discovery.vault.config.auth.{VaultAuthHttpClient, VaultTokenSupplier}
import jakarta.inject.Singleton
import org.reactivestreams.Publisher
import reactor.core.publisher.Mono

import java.nio.file.{Files, Path}
// end::imports[]

@Requires(property = "spec.name", value = "GcpVaultTokenSupplierTest")
// tag::class[]
@Singleton
@BootstrapContextCompatible // <1>
class GcpVaultTokenSupplier(
  authClient: VaultAuthHttpClient,
  @Value("${gcp.vault.jwt-file}") jwtFile: String
) extends VaultTokenSupplier:

  override def getToken: Publisher[String] =
    Mono.fromCallable(() => Files.readString(Path.of(jwtFile)).strip()) // <2>
      .flatMap(jwt => Mono.from(authClient.login("gcp", java.util.Map.of("role", "my-app", "jwt", jwt)))) // <3>
      .map(response => response.auth.clientToken)
// end::class[]
