// ProMa-Engines headless micro-JVM worker, built inside the pinned Suwayomi-Server checkout
// (see ../setup.ps1 / ../setup.sh), which provides the Android compatibility layer,
// OkHttp/Jsoup network helpers, and the APK/DEX loader.
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id(libs.plugins.kotlin.jvm.get().pluginId)
    id(libs.plugins.kotlin.serialization.get().pluginId)
    alias(libs.plugins.shadowjar)
    application
}

/** The engine's own version: the release tag without its "v". CI passes the tag. */
val engineVersion: String = (findProperty("engineVersion") as String?) ?: "0.0.0-dev"

dependencies {
    implementation(project(":server"))
    implementation(project(":AndroidCompat"))
    implementation(project(":AndroidCompat:Config"))
    implementation(project(":server:server-config"))
    implementation(libs.bundles.shared)
    implementation(libs.bundles.okhttp)
    implementation(libs.android.stubs)
    implementation(libs.injekt)
    implementation(libs.bouncycastle)
    implementation(libs.asm)
    // HttpServer in the anime source API serves local video to the player.
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    testImplementation(libs.bundles.sharedTest)
}

application {
    mainClass.set("engine.MainKt")
}

tasks {
    test {
        useJUnitPlatform()
    }

    // The engine reads its version from its own jar's manifest.
    jar {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        manifest { attributes("Implementation-Version" to engineVersion) }
    }

    // Thin engine jar (~300 KB): contains ONLY this repo's engine & Aniyomi source-API code.
    // Paired with `libsJar` so small engine updates never re-download Suwayomi & dependencies.
    val engineJar =
        register<Jar>("engineJar") {
            group = "build"
            description = "Builds the thin engine jar (without third-party/Suwayomi dependencies)."
            dependsOn(classes)
            from(sourceSets["main"].output)
            // The `probe` debugging tool stays out of what users download.
            exclude("spike/**")
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
            archiveBaseName.set("proma-engines")
            archiveVersion.set(engineVersion)
            archiveClassifier.set("")
            destinationDirectory.set(layout.buildDirectory.dir("release"))
            manifest {
                attributes(
                    "Main-Class" to "engine.MainKt",
                    "Class-Path" to "proma-engines-libs.jar",
                    "Implementation-Title" to "ProMa-Engines Worker",
                    "Implementation-Version" to engineVersion,
                )
            }
        }

    // Reusable runtime libraries jar: Suwayomi compatibility layer + all runtime dependencies.
    // Built deterministically (no timestamps, sorted order) so its SHA-256 only changes when
    // upstream Suwayomi or dependencies actually change.
    val libsJar =
        register<ShadowJar>("libsJar") {
            group = "build"
            description = "Builds the deterministic runtime dependencies jar."
            configurations = listOf(project.configurations.runtimeClasspath.get())
            isZip64 = true
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
            archiveFileName.set("proma-engines-libs.jar")
            destinationDirectory.set(layout.buildDirectory.dir("release"))
            manifest {
                attributes(
                    "Implementation-Title" to "ProMa-Engines Libraries",
                    "Multi-Release" to true,
                )
            }
            duplicatesStrategy = DuplicatesStrategy.INCLUDE
            exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC")
            mergeServiceFiles("META-INF/services")
            dependencies {
                // As in Suwayomi's own shadowJar: POM-only GraalVM metapackages can't be expanded.
                exclude(dependency("org.graalvm.js:js-community:.*"))
                exclude(dependency("org.graalvm.js:js:.*"))
            }
        }

    // Builds both split release artifacts into `engine/build/release/`.
    register("releaseAssets") {
        group = "build"
        description = "Builds the split engine jar and runtime libs jar for GitHub Releases."
        dependsOn(engineJar, libsJar)
    }

    // Legacy single-file self-contained fat jar (kept for manual/offline single-file runs).
    shadowJar {
        isZip64 = true
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        archiveBaseName.set("proma-engines")
        archiveVersion.set(engineVersion)
        archiveClassifier.set("all")
        destinationDirectory.set(layout.buildDirectory.dir("fat"))
        manifest {
            attributes(
                "Main-Class" to "engine.MainKt",
                "Implementation-Title" to "ProMa-Engines",
                "Implementation-Version" to engineVersion,
                "Multi-Release" to true,
            )
        }
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/*.EC")
        mergeServiceFiles("META-INF/services")
        dependencies {
            exclude(dependency("org.graalvm.js:js-community:.*"))
            exclude(dependency("org.graalvm.js:js:.*"))
        }
    }

    // Tries one APK end to end and prints where it breaks (see README).
    register<JavaExec>("probe") {
        group = "application"
        classpath = sourceSets["main"].runtimeClasspath
        mainClass.set("spike.MainKt")
        workingDir = rootProject.projectDir
        jvmArgs("-Xss8m")
    }
}
