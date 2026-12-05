// This module is transport-only — it receives StartMatch and hands the roster to
// whatever gamemode wired it. Minestom (through runtime-api) is used only by
// MatchExit, which sends a finished match's players back. The wire is NATS
// now, but the payloads are still the protobuf messages from
// library-grpc-contracts-match, so it builds on gg.grounds.grpc-conventions
// rather than gg.grounds.minestom-conventions;
// grpc-conventions already layers on gg.grounds.kotlin-conventions and wires the
// protoc/grpc-java codegen toolchain (see plugin-config/common and
// plugin-social/common for the same recipe against other
// library-grpc-contracts-* jars), so there is no need to hand-roll the protobuf
// Gradle plugin here.
plugins { id("gg.grounds.grpc-conventions") }

// library-grpc-contracts-match lives outside library-jvm-modules, the only repo
// the root build wires up, so this module needs the same groundsgg wildcard repo
// the root uses for its own dependencies.
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/groundsgg/*")
        credentials {
            username = providers.gradleProperty("github.user").get()
            password = providers.gradleProperty("github.token").get()
        }
    }
}

// The contract is a moving SNAPSHOT, and Gradle caches changing modules for 24
// hours by default. Without this, a proto that merged and published minutes ago
// is invisible: the build silently compiles against a stale copy of the contract.
configurations.all { resolutionStrategy.cacheChangingModulesFor(0, "seconds") }

dependencies {
    // A proto-only jar: the protobuf plugin extracts and compiles it as though it
    // were part of this module's own source set.
    protobuf("gg.grounds:library-grpc-contracts-match:main-SNAPSHOT")

    api(project(":runtime-api"))

    // grpc-conventions already adds grpc-stub/grpc-protobuf (the generated code
    // needs them to compile) and protobuf-java as compileOnly. This module no
    // longer runs a gRPC server so it needs no gRPC transport, but it still
    // parses and serialises the contract's messages, so protobuf-java has to be
    // on the runtime classpath.
    implementation("com.google.protobuf:protobuf-java:4.34.1")
    implementation("io.nats:jnats:2.26.0")
    // Generated grpc-java code references javax.annotation.Generated.
    implementation("javax.annotation:javax.annotation-api:1.3.2")
    implementation("org.slf4j:slf4j-api")

    // The match timeline's histograms go into the runtime's own registry (runtime-core registers
    // it as a service), so this is the same Micrometer runtime-core pins.
    implementation("io.micrometer:micrometer-core:1.16.6")
    // Its trace, exported over OTLP/HTTP. grounds-dependencies does not manage OpenTelemetry. The
    // JDK's HttpClient sends rather than the default OkHttp sender, which would bring OkHttp, Okio
    // and their Kotlin into every gamemode's jar for one POST.
    implementation("io.opentelemetry:opentelemetry-sdk:1.67.0")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp:1.67.0") {
        exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")
    }
    implementation("io.opentelemetry:opentelemetry-exporter-sender-jdk:1.67.0")

    testImplementation("io.micrometer:micrometer-registry-prometheus:1.16.6")
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing:1.67.0")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-jdk14:2.0.18")
}
