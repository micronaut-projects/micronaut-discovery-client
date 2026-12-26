package io.micronaut.discovery.docs

import io.micronaut.context.annotation.{Property, Value}
import io.micronaut.discovery.vault.config.auth.VaultTokenSupplier
import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import org.junit.jupiter.api.Assertions.{assertEquals, assertInstanceOf}
import org.junit.jupiter.api.{AfterEach, Test}
import reactor.core.publisher.Mono

import java.nio.file.{Files, Path}

@Property(name = "spec.name", value = "GcpVaultTokenSupplierTest")
@Property(name = "vault.client.uri", value = "http://localhost:${micronaut.server.port}")
@Property(name = "vault.client.config.enabled", value = "true")
@Property(name = "gcp.vault.jwt-file", value = "${java.io.tmpdir}/gcp-vault-token-supplier-${random.uuid}.jwt")
@MicronautTest
class GcpVaultTokenSupplierTest(tokenSupplier: VaultTokenSupplier, @Value("${gcp.vault.jwt-file}") jwtFile: String):

  @AfterEach
  def deleteJwtFile(): Unit =
    Files.deleteIfExists(Path.of(jwtFile))

  @Test
  def theCustomSupplierLogsInWithTheGcpAuthMethod(): Unit =
    Files.writeString(Path.of(jwtFile), "signed-jwt\n")

    assertInstanceOf(classOf[GcpVaultTokenSupplier], tokenSupplier)
    assertEquals("my-app:signed-jwt", Mono.from(tokenSupplier.getToken).block())
