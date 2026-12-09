import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    // Apply the java-library plugin for API and implementation separation.
    `java-library`
    id("dev.clojurephant.clojure") version "0.9.1"
    kotlin("jvm") version "2.3.20"
    kotlin("plugin.serialization") version "2.3.20"
    kotlin("plugin.allopen") version "2.3.20"
}

allOpen {
    annotations(
        "dev.restate.sdk.annotation.Service",
        "dev.restate.sdk.annotation.VirtualObject",
        "dev.restate.sdk.annotation.Workflow",
    )
}

repositories {
    // Use Maven Central for resolving dependencies.
    mavenCentral()
    maven { url = uri("https://repo.clojars.org/") }
}

dependencies {
    // Use JUnit test framework.
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.0")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.9.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.9.0")

    // kotlin
    implementation(kotlin("stdlib-jdk8"))

    // Restate
    implementation("dev.restate:sdk-kotlin-http:2.11.0")

    // Clojure
    implementation("org.clojure:clojure:1.12.4")
    testRuntimeOnly("dev.clojurephant:jovial:0.4.1")
    nrepl("cider:cider-nrepl:0.49.1")
}

tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
}

// Run the Restate Greeter example as an HTTP endpoint on port 9080.
tasks.register<JavaExec>("runGreeter") {
    group = "application"
    description = "Runs the Restate Greeter example"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.example.greeter.GreeterAppKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// Run all Restate services, virtual objects, and workflows on port 9080.
tasks.register<JavaExec>("runServices") {
    group = "application"
    description = "Runs Greeter, Register, Set, Ingestion service, and IngestWorkflow on port 9080"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.example.workload.ServicesAppKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

// Run the Jepsen-inspired workload generator against the 3-node Restate cluster.
tasks.register<JavaExec>("runWorkload") {
    group = "application"
    description = "Registers services and generates mixed succeeding/failing/suspended workload"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("org.example.workload.WorkloadDriverKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.clojureRepl {
    classpath = files(classpath, sourceSets["main"].output)
    middleware.add("cider.nrepl/cider-middleware")
}

tasks.checkClojure {
    enabled = false
}


// Apply a specific Java toolchain to ease working on different environments.
java.toolchain.languageVersion.set(JavaLanguageVersion.of(25))

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}
