import { Requires } from "java:io.micronaut.context.annotation";
// tag::imports[]
import { BootstrapContextCompatible, Value } from "java:io.micronaut.context.annotation";
import { VaultAuthHttpClient, VaultTokenSupplier } from "java:io.micronaut.discovery.vault.config.auth";
import { Singleton } from "java:jakarta.inject";
import { Files, Path } from "java:java.nio.file";
// end::imports[]

@Requires({ property: "spec.name", value: "GcpVaultTokenSupplierTest" })
// tag::class[]
@Singleton
@BootstrapContextCompatible // <1>
export class GcpVaultTokenSupplier implements VaultTokenSupplier {

    constructor(private readonly authClient: VaultAuthHttpClient,
                @Value("${gcp.vault.jwt-file}") private readonly jwtFile: string) {
    }

    async *getToken(): AsyncIterable<string> {
        const jwt = Files.readString(Path.of(this.jwtFile)).trim(); // <2>
        const response = await this.authClient.login("gcp", { role: "my-app", jwt }); // <3>
        const token = response?.auth()?.clientToken();
        if (token) {
            yield token;
        }
    }
}
// end::class[]
