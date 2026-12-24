// tag::imports[]
import { Get } from "java:io.micronaut.http.annotation";
import { Client } from "java:io.micronaut.http.client.annotation";
import { provided } from "micronaut";
// end::imports[]

// tag::class[]
@Client({ id: "hello-world" })
export abstract class HelloClient {

    @Get("/hello")
    hello(): Promise<string> {
        return provided();
    }
}
// end::class[]
