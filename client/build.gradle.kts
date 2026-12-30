import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The app's logic that needs no Android: turning events into screen state, the replay cursor, and
// the repository contract the screens use. Pure Kotlin/JVM, so its tests run fast on any JDK.
plugins {
    alias(libs.plugins.kotlin.jvm)
    // The fold snapshot the app keeps in its cache (ADR 0022) is the screen state, serialised.
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvmTarget.get()))
    }
}

dependencies {
    // api, because the screen-state types expose protocol types and the repository exposes Flow.
    api(project(":protocol"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.collections.immutable)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // KeyUplinkTest reads the bridge's key vectors, so the app and the bridge filter the same keys.
    // Declared as an input so a changed vector file reruns the test instead of reusing a cached pass.
    inputs
        .file(rootProject.file("bridge/src/test/resources/terminal-input-vectors.txt"))
        .withPropertyName("terminalInputVectors")
        .withPathSensitivity(PathSensitivity.NONE)
}
