plugins {
    id("io.micronaut.build.internal.discovery-client-tests-eureka")
    id("org.graalvm.buildtools.native")
    id("io.micronaut.library") version "5.1.0"
}

dependencies {
    testImplementation(mn.micronaut.jackson.databind)
    testImplementation(projects.micronautDiscoveryClient)
    testRuntimeOnly(mnTest.junit.platform.suite)
}

micronaut {
    version.set(libs.versions.micronaut.platform.get())
}
graalvmNative {
    toolchainDetection.set(false)
    metadataRepository {
        enabled.set(true)
    }
}
