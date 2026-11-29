import java.util.Properties

buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        // LiteRT-LM is compiled with Kotlin 2.4, newer than the version built into this Android plugin.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.4.1"
}

// Release signing comes from keystore.properties, which is never committed (see .gitignore).
val keystore = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}

// Public release builds pass -PpublicRelease, which ignores every key and server setting in local.properties,
// so nothing from the build machine ends up in a shared APK.
val publicRelease = project.hasProperty("publicRelease")
fun local(name: String) = if (publicRelease) "" else localProperties.getProperty(name, "").trim()

// The Groq key for Online mode comes from local.properties (never committed). Empty means offline-only.
val groqKey = local("GROQ_API_KEY")

// The LiveKit voice server (server/CONTRACT.md section 7). Both blank means the bridge is never created and
// calls behave exactly as in v1.1.0.
val voiceTokenUrl = local("VOICE_SERVER_TOKEN_URL")
val voiceSecret = local("VOICE_SERVER_SECRET")
require(voiceTokenUrl.none { it == '"' || it == '\\' } && voiceSecret.none { it == '"' || it == '\\' }) {
    "VOICE_SERVER_* in local.properties must not contain quotes or backslashes"
}

android {
    namespace = "app.offlinevoice.callprobe"
    compileSdk = 36

    defaultConfig {
        // Kept from the first builds so existing installs keep their Shizuku grant and app ops.
        applicationId = "app.offlinevoice.callprobe"
        minSdk = 34
        targetSdk = 36
        versionCode = 3
        versionName = "2.0.0-preview"
        buildConfigField("String", "GROQ_API_KEY", "\"$groqKey\"")
        buildConfigField("String", "VOICE_SERVER_TOKEN_URL", "\"$voiceTokenUrl\"")
        buildConfigField("String", "VOICE_SERVER_SECRET", "\"$voiceSecret\"")
        // Android blocks http:// and ws:// unless the manifest allows it. Only a build configured with an
        // http:// server URL does, and the app itself still refuses cleartext to anything but Tailscale.
        manifestPlaceholders["usesCleartext"] = voiceTokenUrl.startsWith("http://", ignoreCase = true).toString()
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    signingConfigs {
        if (keystore.isNotEmpty()) {
            create("release") {
                storeFile = file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            // ponytail: no R8 shrinking. Shizuku's AIDL, sherpa-onnx and LiteRT-LM all use JNI and
            // reflection; add keep rules and turn it on once there's a way to test every call path.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures {
        aidl = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(files("sherpa-onnx-2.0.1.aar"))
    // Pinned to a release more than two weeks old. Only used when the voice server settings are filled in.
    implementation("io.livekit:livekit-android:2.30.0")
    testImplementation("junit:junit:4.13.2")
    // Android's own org.json is a stub in host unit tests.
    testImplementation("org.json:json:20240303")
}
