import { Property, Value } from "java:io.micronaut.context.annotation";
import { VaultTokenSupplier } from "java:io.micronaut.discovery.vault.config.auth";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Files, Path } from "java:java.nio.file";
import { Assertions, Test } from "java:org.junit.jupiter.api";

@Property({ name: "spec.name", value: "GcpVaultTokenSupplierTest" })
@Property({ name: "vault.client.uri", value: "http://localhost:${micronaut.server.port}" })
@Property({ name: "vault.client.config.enabled", value: "true" })
@Property({ name: "gcp.vault.jwt-file", value: "${java.io.tmpdir}/gcp-vault-token-supplier-${random.uuid}.jwt" })
@MicronautTest
export class GcpVaultTokenSupplierTest {

    @Inject private readonly tokenSupplier!: VaultTokenSupplier;

    @Value("${gcp.vault.jwt-file}") private readonly jwtFile!: string;

    @Test
    async theCustomSupplierLogsInWithTheGcpAuthMethod(): Promise<void> {
        const file = Files.writeString(Path.of(this.jwtFile), "signed-jwt\n");
        try {
            const tokens: string[] = [];
            for await (const token of this.tokenSupplier.getToken()) {
                tokens.push(token);
            }
            Assertions.assertEquals("my-app:signed-jwt", tokens.join());
        } finally {
            Files.delete(file);
        }
    }
}
