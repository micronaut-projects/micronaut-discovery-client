// tag::imports[]
import { HttpClient } from "java:io.micronaut.http.client";
import { Client } from "java:io.micronaut.http.client.annotation";
import { Inject, Singleton } from "java:jakarta.inject";
// end::imports[]

// tag::class[]
@Singleton
export class HelloService {

    @Client({ id: "hello-world" })
    @Inject
    private readonly httpClient!: HttpClient;

    async hello(): Promise<string | null> {
        return await this.httpClient.retrieve("/hello");
    }
}
// end::class[]
