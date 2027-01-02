import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm")
    id("com.vanniktech.maven.publish")
}

group = "com.ticksnick"
version = rootProject.version

repositories {
    mavenCentral()
}

// The oldest version supported, so that no user is made to upgrade. `-Pcoroutines=1.11.0` builds and tests against another.
val coroutines = providers.gradleProperty("coroutines").getOrElse("1.7.0")

dependencies {
    // Core's public API only: no friend paths, so whatever this module needs from core and cannot reach is a
    // question for core, asked out loud.
    api(rootProject)
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutines")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

// The labels switched off: a property read as the program starts, so a JVM that has it from the start.
val labelsOff = "com/ticksnick/co/LabelsOffTest*"
val labelsOffTest by tasks.registering(Test::class) {
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include(labelsOff)
    systemProperty("ticksnick", "off")
}

tasks.test {
    useJUnitPlatform()
    exclude(labelsOff)
    dependsOn(labelsOffTest)
}

// How it is published is in the root build file.
mavenPublishing {
    coordinates("com.ticksnick", "ticksnick-co", version.toString())
    pom {
        name.set("ticksnick-co")
        description.set(
            "Kotlin coroutines for the TickSnick profiler: each coroutine is followed from thread to thread, " +
                    "so a label may hold suspend calls."
        )
    }
}

// The tests read what core recorded, its internals, as core's own tests do; the main code keeps to the public API.
val core: File = rootProject.layout.buildDirectory.get().asFile
tasks.named<KotlinCompile>("compileTestKotlin") {
    friendPaths.from(libraries.filter { it.toPath().startsWith(core.toPath()) })
}
