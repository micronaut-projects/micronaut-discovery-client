package io.micronaut.discovery.docs

import io.micronaut.context.annotation.Requires
import io.micronaut.http.annotation.{Controller, Post}

/** Stands in for the Vault GCP auth method: the client token echoes the role and the JWT of the login request. */
@Requires(property = "spec.name", value = "GcpVaultTokenSupplierTest")
@Controller("/v1/auth/gcp")
class GcpVaultAuthController:

  @Post("/login")
  def login(role: String, jwt: String): String =
    s"""{"auth":{"client_token":"$role:$jwt"}}"""
