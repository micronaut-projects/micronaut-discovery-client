import { Requires } from "java:io.micronaut.context.annotation";
import { Controller, Get } from "java:io.micronaut.http.annotation";

// The "hello-world" service the examples discover
@Requires({ property: "spec.name", value: "HelloClientTest" })
@Controller("/hello")
export class HelloController {

    @Get()
    index(): string {
        return "Hello World";
    }
}
