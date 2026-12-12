/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package example.vault;

import io.micronaut.context.annotation.BootstrapContextCompatible;
import io.micronaut.context.annotation.Requires;
import io.micronaut.context.annotation.Value;
import io.micronaut.discovery.vault.config.auth.VaultAuthHttpClient;
import io.micronaut.discovery.vault.config.auth.VaultTokenSupplier;
import jakarta.inject.Singleton;
import org.reactivestreams.Publisher;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * A token supplier of an application, outside the packages of the module, configured by the configuration of the
 * application, like the GCP token supplier of the guide.
 */
@Singleton
@BootstrapContextCompatible
@Requires(property = ConfiguredVaultTokenSupplier.JWT_FILE)
public class ConfiguredVaultTokenSupplier implements VaultTokenSupplier {

    public static final String JWT_FILE = "example.vault.jwt-file";

    private final VaultAuthHttpClient authClient;
    private final Path jwtFile;

    public ConfiguredVaultTokenSupplier(VaultAuthHttpClient authClient, @Value("${" + JWT_FILE + "}") String jwtFile) {
        this.authClient = authClient;
        this.jwtFile = Path.of(jwtFile);
    }

    @Override
    public Publisher<String> getToken() {
        return Mono.fromCallable(() -> Files.readString(jwtFile).strip())
            .flatMap(jwt -> Mono.from(authClient.login("gcp", Map.of("role", "my-app", "jwt", jwt))))
            .map(response -> response.auth().clientToken());
    }
}
