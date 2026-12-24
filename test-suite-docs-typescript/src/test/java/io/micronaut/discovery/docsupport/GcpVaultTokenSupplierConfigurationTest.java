package io.micronaut.discovery.docsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micronaut.context.ApplicationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code GcpVaultTokenSupplier} of the guide supplies the token while the configuration of an application is read
 * from Vault, before the beans of the application exist.
 */
class GcpVaultTokenSupplierConfigurationTest {

    @TempDir
    Path directory;

    private HttpServer vault;
    private Path jwtFile;

    @BeforeEach
    void startVault() throws IOException {
        jwtFile = Files.writeString(directory.resolve("gcp.jwt"), "signed-jwt\n");
        vault = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        vault.createContext("/v1/auth/gcp/login", exchange -> respond(exchange, 200, "{\"auth\":{\"client_token\":\"gcp-token\"}}"));
        vault.createContext("/v1/secret/", exchange -> {
            boolean loggedIn = "gcp-token".equals(exchange.getRequestHeaders().getFirst("X-Vault-Token"));
            respond(exchange, loggedIn ? 200 : 403, "{\"data\":{\"data\":{\"greeting\":\"Hello Vault\"},\"metadata\":{}}}");
        });
        vault.start();
    }

    @AfterEach
    void stopVault() {
        vault.stop(0);
    }

    @Test
    void suppliesTheTokenOfAVaultImport() {
        try (ApplicationContext context = ApplicationContext.run(Map.of(
                "spec.name", "GcpVaultTokenSupplierTest",
                "gcp.vault.jwt-file", jwtFile.toString(),
                "micronaut.config.import", "vault://localhost:" + vault.getAddress().getPort() + "/application?kv-version=V2&secret-engine-name=secret"))) {
            assertEquals("Hello Vault", context.getRequiredProperty("greeting", String.class));
        }
    }

    @Test
    void suppliesTheTokenOfTheLegacyBootstrapConfiguration() {
        try (ApplicationContext context = ApplicationContext.builder(Map.of(
                "spec.name", "GcpVaultTokenSupplierTest",
                "gcp.vault.jwt-file", jwtFile.toString(),
                "micronaut.application.name", "application",
                "micronaut.config-client.enabled", true,
                "vault.client.config.enabled", true,
                "vault.client.kv-version", "V2",
                "vault.client.secret-engine-name", "secret",
                "vault.client.uri", "http://localhost:" + vault.getAddress().getPort())).bootstrapEnvironment(true).start()) {
            assertEquals("Hello Vault", context.getRequiredProperty("greeting", String.class));
        }
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        exchange.getRequestBody().readAllBytes();
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
