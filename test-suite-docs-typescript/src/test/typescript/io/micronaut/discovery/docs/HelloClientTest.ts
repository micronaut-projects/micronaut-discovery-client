import { Property } from "java:io.micronaut.context.annotation";
import { MicronautTest } from "java:io.micronaut.test.extensions.junit5.annotation";
import { Inject } from "java:jakarta.inject";
import { Assertions, Test } from "java:org.junit.jupiter.api";
import { HelloClient } from "./HelloClient";
import { HelloService } from "./HelloService";

@Property({ name: "spec.name", value: "HelloClientTest" })
@MicronautTest
export class HelloClientTest {

    @Inject private readonly helloClient!: HelloClient;

    @Inject private readonly helloService!: HelloService;

    @Test
    async theDeclarativeClientResolvesTheHelloWorldService(): Promise<void> {
        Assertions.assertEquals("Hello World", await this.helloClient.hello());
    }

    @Test
    async theInjectedHttpClientResolvesTheHelloWorldService(): Promise<void> {
        Assertions.assertEquals("Hello World", await this.helloService.hello());
    }
}
