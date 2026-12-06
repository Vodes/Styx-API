val ktorVersion = providers.gradleProperty("ktorVersion").get()
val logbackVersion = providers.gradleProperty("logbackVersion").get()
val brotliVersion = providers.gradleProperty("brotliVersion").get()

plugins {
    kotlin("jvm") version "2.4.21"
    id("io.ktor.plugin") version "3.6.2"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

ktlint {
    version.set("1.8.0")
    filter {
        exclude { element ->
            element.file.invariantSeparatorsPath.contains("/build/generated/")
        }
    }
}

group = "moe.styx"
version = "0.6.4"

application {
    mainClass.set("moe.styx.ApplicationKt")

    val isDevelopment: Boolean = project.ext.has("development")
    applicationDefaultJvmArgs = listOf("-Dio.ktor.development=$isDevelopment")
}

repositories {
    mavenCentral()
    maven("https://repo.styx.moe/releases")
    maven("https://repo.styx.moe/snapshots")
}

dependencies {
    implementation(kotlin("stdlib-jdk8"))
    implementation("moe.styx:styx-common:0.7.3")
    implementation("moe.styx:styx-db:0.6.3")
    implementation("moe.styx:styx-lib-mal:0.0.4")

    // Ktor
    implementation("io.ktor:ktor-server-core-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-resources:$ktorVersion")
    implementation("io.ktor:ktor-server-compression-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-compression-zstd:$ktorVersion")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-default-headers-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-partial-content-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-auto-head-response:$ktorVersion")
    implementation("io.ktor:ktor-server-sessions:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktorVersion")
    implementation("io.ktor:ktor-serialization-kotlinx-cbor-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-websockets-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-netty-jvm:$ktorVersion")
    implementation("io.ktor:ktor-server-call-logging:$ktorVersion")
    implementation("io.ktor:ktor-network-tls-jvm:$ktorVersion")
    implementation("ch.qos.logback:logback-classic:$logbackVersion")

    // Misc
    implementation("io.github.z4kn4fein:semver:3.1.0")
    implementation("org.postgresql:postgresql:42.7.15")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktorVersion")
    testImplementation("io.ktor:ktor-client-websockets-jvm:$ktorVersion")

    // Brotli
//    implementation("com.aayushatharva.brotli4j:brotli4j:$brotliVersion")
//    runtimeOnly("com.aayushatharva.brotli4j:native-windows-x86_64:$brotliVersion")
//    runtimeOnly("com.aayushatharva.brotli4j:native-windows-aarch64:$brotliVersion")
//    runtimeOnly("com.aayushatharva.brotli4j:native-linux-x86_64:$brotliVersion")
//    runtimeOnly("com.aayushatharva.brotli4j:native-linux-aarch64:$brotliVersion")
}

kotlin {
    jvmToolchain(21)
}

tasks.register("shadow-ci") {
    dependsOn("buildFatJar")
    doLast {
        val buildDir = File(projectDir, "build")
        buildDir.walk().find { it.extension == "jar" && it.name.contains("-all") }?.copyTo(File(projectDir, "app.jar"))
    }
}
