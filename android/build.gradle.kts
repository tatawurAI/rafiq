import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The network security config of the benchmark build, written at build time so a throwaway test CA can be trusted
// without any CA being committed. See scripts/perf/README.md.
abstract class WritePerfNetworkConfig : DefaultTask() {
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val ca: RegularFileProperty

    @get:OutputDirectory
    abstract val out: DirectoryProperty

    @TaskAction
    fun write() {
        val root = out.get().asFile
        root.deleteRecursively()
        val xml = root.resolve("xml").apply { mkdirs() }
        val trusted = StringBuilder("      <certificates src=\"system\" />\n")
        if (ca.isPresent) {
            val raw = root.resolve("raw").apply { mkdirs() }
            ca.get().asFile.copyTo(raw.resolve("perf_ca.pem"))
            trusted.append("      <certificates src=\"@raw/perf_ca\" />\n")
        }
        xml.resolve("perf_network_security_config.xml").writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<network-security-config>\n  <base-config>\n" +
                "    <trust-anchors>\n$trusted    </trust-anchors>\n  </base-config>\n</network-security-config>\n",
        )
    }
}

// The Android app. The Android Gradle plugin compiles Kotlin itself, so only the
// Compose compiler plugin is applied alongside it.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Generates the Room database code for the data layer.
    alias(libs.plugins.ksp)
}

android {
    namespace = "ai.tatawur.rafiq"
    compileSdk {
        version =
            release(
                libs.versions.android.compileSdk
                    .get()
                    .toInt(),
            ) {
                minorApiLevel =
                    libs.versions.android.compileSdkMinor
                        .get()
                        .toInt()
            }
    }

    defaultConfig {
        // termlib ships native code for four ABIs. Rafiq runs on arm64 phones only.
        ndk { abiFilters += listOf("arm64-v8a") }
        applicationId = "ai.tatawur.rafiq"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        targetSdk =
            libs.versions.android.targetSdk
                .get()
                .toInt()
        versionCode = 1
        versionName = providers.gradleProperty("rafiq.version").get()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    }

    buildFeatures {
        compose = true
        // BuildConfig.DEBUG turns on WebView debugging in debug builds only (see LockedWebView).
        buildConfig = true
    }

    buildTypes {
        // R8 shrinks, optimises and renames the code, and drops unused resources. proguard-rules.pro says what it
        // must keep and why. Line numbers stay, so a crash report maps back through mapping.txt.
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // A release build you can profile and install beside the real app, for the timings in scripts/perf. Same
        // code, flags and R8 as release, debug key, and `profileable` so Android's tools can read it.
        create("benchmark") {
            initWith(getByName("release"))
            // `-Prafiq.profileCapture=true` builds it without R8, for scripts/perf/capture-profile.sh: a baseline
            // profile names classes and methods as the source does, and R8 rewrites it when it renames them.
            if (providers.gradleProperty("rafiq.profileCapture").orNull == "true") {
                isMinifyEnabled = false
                isShrinkResources = false
            }
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".benchmark"
            versionNameSuffix = "-benchmark"
            matchingFallbacks += "release"
        }
    }

    // The benchmark build runs the release code, including its LaunchSessions.kt, so it shares that folder.
    sourceSets
        .getByName("benchmark")
        .kotlin.directories
        .add("src/release/kotlin")

    // The release APK is built unsigned and signed afterwards by the release workflow, so no signing key is
    // ever in the Gradle process. RAFIQ_VERSION_CODE lets the release raise versionCode above 1.
    providers.environmentVariable("RAFIQ_VERSION_CODE").orNull?.let { code ->
        defaultConfig.versionCode = code.toInt()
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("benchmark")) { variant ->
        // The release and debug unit tests already cover the same code.
        variant.hostTests["UnitTest"]?.enable = false
    }
    onVariants(selector().withBuildType("benchmark")) { variant ->
        val config =
            tasks.register<WritePerfNetworkConfig>("writePerfNetworkConfig") {
                providers.gradleProperty("rafiq.perfCa").orNull?.let { ca.set(file(it)) }
                out.set(layout.buildDirectory.dir("generated/perfNetworkConfig"))
            }
        variant.sources.res?.addGeneratedSourceDirectory(config, WritePerfNetworkConfig::out)
    }
}

// `-Prafiq.composeReports=true` writes the Compose compiler's stability and skippability reports to
// android/build/compose_compiler. Off by default, because it slows the build.
if (providers.gradleProperty("rafiq.composeReports").orNull == "true") {
    composeCompiler {
        reportsDestination = layout.buildDirectory.dir("compose_compiler")
        metricsDestination = layout.buildDirectory.dir("compose_compiler")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvmTarget.get()))
    }
}

dependencies {
    implementation(project(":client"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    debugImplementation(libs.compose.ui.tooling)

    // The data layer: event cache, network, token storage and app lifecycle.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.okhttp)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)

    // Screens, navigation and chat rendering.
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.markdown.renderer.m3)

    // Fold posture for the half-folded layout.
    implementation(libs.window)

    // The cover-screen widget, and the previews of its states.
    implementation(libs.glance.appwidget)
    implementation(libs.glance.preview)
    debugImplementation(libs.glance.appwidget.preview)

    // The Terminal view's emulator.
    implementation(libs.termlib)

    // Push through a UnifiedPush distributor such as ntfy (ADR 0010).
    implementation(libs.unifiedpush.connector)
    // Scanning the pairing QR code: CameraX for the camera, ZXing core to decode. No Google Play services.
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.zxing.core)

    // Installs the baseline profile (src/main/baseline-prof.txt) on phones whose app store does not, such as an
    // APK installed by hand, and lets scripts/perf/capture-profile.sh ask the app to save its profile.
    implementation(libs.profileinstaller)

    // JVM unit tests for the screens' state holders.
    testImplementation(testFixtures(project(":client")))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // DataExclusionTest reads the manifest and the backup rules from the source tree. Declared as inputs, so a
    // change to them reruns the test instead of reusing a cached pass.
    inputs
        .files("src/main/AndroidManifest.xml", "src/main/res/xml")
        .withPropertyName("backupRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
