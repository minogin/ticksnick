import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar

plugins {
    kotlin("jvm") version "2.4.10"
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "com.ticksnick"
version = "0.10.0"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))
}

// Compiled against Java 21, so an API added after 21 fails here and not at a user's run time.
kotlin {
    jvmToolchain(21)
}

tasks.named<Jar>("jar") {
    // `java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli render <folder>`
    manifest { attributes("Main-Class" to "com.ticksnick.Cli") }
}

// `./gradlew cli --args="render profiles/after"`, `--args="diff profiles/before profiles/after"`.
tasks.register<JavaExec>("cli") {
    group = "application"
    description = "render a folder of runs, or diff two: --args=\"[options] render <folder>\" | --args=\"[options] diff <before> <after>\"; options: --unicode, --view brief|full, --lens <name>, --filter '<condition>' (repeatable)"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.ticksnick.Cli")
    // Gradle reads the program's output as UTF-8; without this, Java writes the platform's charset and
    // --unicode arrives garbled.
    jvmArgs("-Dstdout.encoding=UTF-8")
}

// Test classes that each get a JVM of their own: the registry is process-wide, and the other tests
// fill nearly all of its coarse ids.
val ownJvm = listOf(
    "com/ticksnick/JavaCallerTest*", "com/ticksnick/CallsPerParentTest*", "com/ticksnick/AllocationsTest*", "com/ticksnick/ContextTest*",
    "com/ticksnick/ParallelismLensTest*", "com/ticksnick/StrandCasesTest*", "com/ticksnick/LoadAheadTest*",
)

val ownJvmTest by tasks.registering(Test::class) {
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include(ownJvm)
    forkEvery = 1
}

tasks.test {
    useJUnitPlatform()
    exclude(ownJvm)
    dependsOn(ownJvmTest)
}

// `./gradlew publishToMavenCentral` uploads a signed deployment; "Publish" on
// central.sonatype.com/publishing/deployments releases it. Credentials and the signing key live in
// ~/.gradle/gradle.properties: mavenCentralUsername, mavenCentralPassword, signingInMemoryKey,
// signingInMemoryKeyPassword. Both modules go up in one deployment, in one version. What they share is here; each
// has its coordinates, name and description in its own build file.
allprojects {
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> { publishAsOurs(this) }
    }
}

mavenPublishing {
    coordinates("com.ticksnick", "ticksnick", version.toString())
    pom {
        name.set("ticksnick")
        description.set(
            "A profiler for Kotlin and Java: label your own operations, short or long, and see which one " +
                    "takes the time, and whether it works or waits."
        )
    }
}

fun Project.publishAsOurs(publishing: MavenPublishBaseExtension) = with(publishing) {
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
    publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
    pom {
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
