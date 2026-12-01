import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/** The oldest kotlinx-coroutines with everything used here: what this module asks for, and is built and tested on. */
val kotlinxOldest = "1.7.0"

/** The newest kotlinx-coroutines it is tested on as well (`testNewest`). */
val kotlinxNewest = "1.11.0"

plugins {
    kotlin("jvm")
    id("com.vanniktech.maven.publish")
}

group = "com.ticksnick"
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    api(rootProject)
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinxOldest")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

// TickSnick's internals are this module's to use, as a module's tests use its main code: the two are
// built from one source and released together, always at the same version.
val core: File = rootProject.layout.buildDirectory.get().asFile
tasks.withType<KotlinCompile>().configureEach {
    friendPaths.from(libraries.filter { it.toPath().startsWith(core.toPath()) })
}

// The same tests on the newest kotlinx-coroutines, which a user's build picks over the oldest.
val newestRuntime by configurations.creating {
    isCanBeConsumed = false
    extendsFrom(configurations.testImplementation.get(), configurations.testRuntimeOnly.get())
    val testRuntime = configurations.testRuntimeClasspath.get().attributes
    attributes {
        testRuntime.keySet().forEach { @Suppress("UNCHECKED_CAST") attribute(it as Attribute<Any>, testRuntime.getAttribute(it)!!) }
    }
    resolutionStrategy.force("org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinxNewest")
}

val testNewest by tasks.registering(Test::class) {
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.main.get().output + sourceSets.test.get().output + newestRuntime
}

tasks.test {
    useJUnitPlatform()
    dependsOn(testNewest)
}

mavenPublishing {
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
    coordinates("com.ticksnick", "ticksnick-co", version.toString())
    pom {
        name.set("ticksnick-co")
        description.set(
            "TickSnick for Kotlin coroutines: a label opened in a coroutine stays with it across " +
                    "suspensions and threads, and the coroutines it starts are placed under it."
        )
        inceptionYear.set("2026")
        url.set("https://github.com/minogin/ticksnick")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("minogin")
                name.set("Andrey Minogin")
                url.set("https://github.com/minogin")
            }
        }
        scm {
            url.set("https://github.com/minogin/ticksnick")
            connection.set("scm:git:https://github.com/minogin/ticksnick.git")
            developerConnection.set("scm:git:ssh://git@github.com/minogin/ticksnick.git")
        }
    }
}
