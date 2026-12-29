import { Requires } from "java:io.micronaut.context.annotation";
import { Controller, Post } from "java:io.micronaut.http.annotation";

// Stands in for the Vault GCP auth method: the client token echoes the role and the JWT of the login request
@Requires({ property: "spec.name", value: "GcpVaultTokenSupplierTest" })
@Controller("/v1/auth/gcp")
export class GcpVaultAuthController {

    @Post("/login")
    login(role: string, jwt: string): string {
        return `{"auth":{"client_token":"${role}:${jwt}"}}`;
    }
}
