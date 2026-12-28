// Two things in one app while the native app is built (issues #12, #13):
//   - MainActivity: a small shell around the web app (the bridge must run with GM_SERVE_WEB=1).
//   - app/AppActivity: the native app (Kotlin, Jetpack Compose), built against
//     docs/bridge-protocol.md. It replaces the shell once it does everything the web app does.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystorePath: String? = System.getenv("GM_KEYSTORE")?.takeIf { it.isNotBlank() }
val requireSigning: Boolean = System.getenv("GM_REQUIRE_SIGNING") in setOf("1", "true")
if (requireSigning || keystorePath != null) {
    val missing = listOf("GM_KEYSTORE", "GM_KEYSTORE_PASSWORD", "GM_KEY_ALIAS", "GM_KEY_PASSWORD")
        .filter { System.getenv(it).isNullOrBlank() }
    if (missing.isNotEmpty()) {
        throw GradleException("Release signing is incomplete (missing ${missing.joinToString()}). All four signing variables must be set so APKs share the same signature.")
    }
    if (!file(keystorePath!!).isFile) {
        throw GradleException("GM_KEYSTORE file not found: $keystorePath")
    }
}

// The release channel: stable (the default, from main) or edge (GM_CHANNEL=edge, from the edge
// branch, see .github/workflows/edge-release.yml). An edge build is its own app, beside the stable
// one: its id ends in .edge, it is called "Grove Edge", and src/channel/edge/res holds what differs.
val channel: String = System.getenv("GM_CHANNEL")?.takeIf { it.isNotBlank() } ?: "stable"
require(channel == "stable" || channel == "edge") { "GM_CHANNEL must be stable or edge, not '$channel'" }
val releaseRepo: String = System.getenv("GM_RELEASE_REPO")?.takeIf { it.isNotBlank() } ?: "bareridge/grove-mobile"
val appId = "com.jjrpf.grovemobile" + if (channel == "edge") ".edge" else ""

// Push needs the person's own Firebase project: its google-services.json stays out of the repo
// (.gitignore; CI writes it from the GOOGLE_SERVICES_JSON_BASE64 secret). Without it the build works
// with push off, and the app says so (BuildConfig.PUSH). With it, it must list this build's app:
// Google's plugin would otherwise stop with "No matching client found", which doesn't say what to do.
val googleServices = file("google-services.json")
val push = googleServices.exists()
if (push) {
    val doc = try { groovy.json.JsonSlurper().parse(googleServices) as Map<*, *> } catch (e: Exception) {
        throw GradleException("android/app/google-services.json isn't JSON (${e.message}). Download it again from the Firebase console (README: Android push).")
    }
    val listed = (doc["client"] as? List<*>).orEmpty().mapNotNull { ((it as? Map<*, *>)?.get("client_info") as? Map<*, *>)?.let { ci -> (ci["android_client_info"] as? Map<*, *>)?.get("package_name") as? String } }
    if (appId !in listed) throw GradleException(
        "android/app/google-services.json has no Android app for $appId, which this $channel build is (it lists: ${listed.ifEmpty { listOf("none") }.joinToString()}). " +
            "In the Firebase console add an Android app with the package $appId to the same project, download google-services.json again (it then lists both apps), " +
            "and replace this file, or the GOOGLE_SERVICES_JSON_BASE64 secret for CI builds. See the README's Android push. Or remove the file to build without push."
    )
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.jjrpf.grovemobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jjrpf.grovemobile"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GM_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("GM_VERSION_NAME") ?: "0.0.0-dev"
        if (channel == "edge") applicationIdSuffix = ".edge"
        // Whether Firebase was compiled in: the bridge's page says plainly when it wasn't.
        buildConfigField("boolean", "PUSH", push.toString())
        buildConfigField("String", "RELEASE_CHANNEL", "\"$channel\"")
        buildConfigField("String", "RELEASE_REPO", "\"$releaseRepo\"")
    }

    sourceSets["main"].res.srcDir("src/channel/$channel/res")

    signingConfigs {
        // Set by the release workflow from repository secrets. Without them the
        // release build falls back to the debug key (see README).
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("GM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GM_KEY_ALIAS")
                keyPassword = System.getenv("GM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (keystorePath != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    // Compose UI tests run on the JVM under Robolectric, so CI needs no emulator.
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            // Screen pixels in tests (ShotUiTest) are drawn the way a phone draws them.
            it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
            // A failure's message and stack in the log: CI is where these run.
            it.testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    // BiometricPrompt unlocks the Keystore key that signs a secret approval; it needs a FragmentActivity.
    implementation("androidx.biometric:biometric:1.1.0")
    // biometric:1.1.0 pulls fragment:1.2.5, whose FragmentActivity rejects ActivityResultRegistry's
    // >16-bit request codes from activity-compose:1.9.3 (GH-21).
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // One WebSocket per bridge.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Pairing by QR: CameraX shows the camera, ZXing (pure Kotlin/Java, no Google services) reads the code.
    implementation("androidx.camera:camera-core:1.4.0")
    implementation("androidx.camera:camera-camera2:1.4.0")
    implementation("androidx.camera:camera-lifecycle:1.4.0")
    implementation("androidx.camera:camera-view:1.4.0")
    implementation("com.google.zxing:core:3.5.3")
    // ML-KEM-768 (FIPS 203) for grove-input-v2 / grove-vault-v2: a vetted library, no hand-rolled crypto. Lightweight API only, no provider.
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    // Firebase Cloud Messaging: wakes the app with a data message, no foreground service.
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")
    // UnifiedPush: the Firebase-free way to wake the app, through a distributor app (ntfy, Sunup) the person installs.
    // 3.0.x is the newest line built with the Kotlin this project uses (3.1+ needs Kotlin 2.2).
    implementation("org.unifiedpush.android:connector:3.0.10")

    // The protocol and address logic are plain Kotlin and are tested on the JVM, where
    // Android's org.json is not available.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // Compose UI tests (the chat's copy buttons), on the JVM with Robolectric.
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core:1.6.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
