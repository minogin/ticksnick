plugins {
    kotlin("jvm")
}

group = "com.ticksnick"
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    // Core's public API only: no friend paths, so whatever this module needs from core and cannot reach is a
    // question for core, asked out loud.
    api(rootProject)
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}
