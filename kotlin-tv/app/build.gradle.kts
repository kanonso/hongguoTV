import groovy.json.JsonSlurper
import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("android")
}

val legacyAudio = providers.gradleProperty("legacyAudio").map { it.toBooleanStrict() }.getOrElse(false)
if (!legacyAudio) layout.buildDirectory.set(file("build/platform"))

// Upstream versions are pinned in one reviewed lockfile; the scheduled updater opens a PR on change.
@Suppress("UNCHECKED_CAST")
val upstreamComponents = JsonSlurper().parse(rootProject.file("UPSTREAM_COMPONENTS.json")) as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
val pinnedComponents = upstreamComponents["components"] as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
val openHongguo = pinnedComponents["openhongguo"] as Map<String, Any?>
@Suppress("UNCHECKED_CAST")
val hongguoJsModule = pinnedComponents["hongguoJsModule"] as Map<String, Any?>
val openHongguoVersion = openHongguo["version"] as String
val openHongguoCommit = openHongguo["commit"] as String
val hongguoJsModuleVersion = hongguoJsModule["version"] as String
val openHongguoAarName = "openhongguo-$openHongguoVersion-android-16kb.aar"

// Keep the generated AAR in the root build directory so both audio variants share it.
val openHongguoOutputDirectory = rootProject.layout.buildDirectory.dir("openhongguo-16kb")
val openHongguoAar = openHongguoOutputDirectory.map { it.file(openHongguoAarName) }
val buildOpenHongguo16kb = tasks.register<Exec>("buildOpenHongguo16kb") {
    group = "build setup"
    description = "Builds and verifies the pinned OpenHongguo Android SDK with 16KB ELF alignment."
    val script = rootProject.file("tools/build_openhongguo_16kb.sh")
    inputs.file(script)
    inputs.property("openHongguoSourceCommit", openHongguoCommit)
    inputs.property("gomobileVersion", "v0.0.0-20261011034528-197770444867")
    inputs.property("androidNdkVersion", "27.1.12297006")
    outputs.file(openHongguoAar)
    environment("OPENHONGGUO_OUT_DIR", openHongguoOutputDirectory.get().asFile.absolutePath)
    providers.environmentVariable("OPENHONGGUO_SOURCE_DIR").orNull
        ?.takeIf { it.isNotBlank() }
        ?.let { environment("OPENHONGGUO_SOURCE_DIR", it) }
    commandLine("bash", script.absolutePath)
}
val openHongguoAarDependency = files(openHongguoAar).builtBy(buildOpenHongguo16kb)

// Make local assemble/test tasks build the pinned 16KB AAR before Android variants configure.
tasks.configureEach {
    if (name == "preBuild") dependsOn(buildOpenHongguo16kb)
}

val signingProperties =
    Properties().apply {
        val config = rootProject.file("keystore.properties")
        if (config.exists()) config.inputStream().use { load(it) }
    }

fun signingValue(env: String, key: String): String? =
    System.getenv(env) ?: signingProperties.getProperty(key)

android {
    namespace = "com.hongguotv.nativeapp"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.hongguotv.nativeapp"
        testInstrumentationRunner = "com.hongguotv.nativeapp.LivePlaybackInstrumentation"
        manifestPlaceholders["appLabel"] = "hongguoTV"
        minSdk = 21
        if (!legacyAudio) minSdk = 23
        buildConfigField("boolean", "LEGACY_AUDIO", legacyAudio.toString())
        buildConfigField("String", "OPENHONGGUO_VERSION", "\"$openHongguoVersion\"")
        buildConfigField("String", "HONGGUO_JS_MODULE_VERSION", "\"$hongguoJsModuleVersion\"")
        targetSdk = 36
        versionCode = System.getenv("HONGGUOTV_VERSION_CODE")?.toInt() ?: 43
        versionName = System.getenv("HONGGUOTV_VERSION_NAME") ?: "0.16.22"
    }
    // Publish explicit ARM installer choices plus a universal updater fallback.
    splits {
        abi {
            isEnable = !legacyAudio
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }
    buildFeatures { buildConfig = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // API 21/22 cases run in the compatibility build; the platform APK cannot install there.
            if (!legacyAudio) it.systemProperty("robolectric.enabledSdks", (23..36).joinToString(","))
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central")
            it.systemProperty(
                "robolectric.dependency.repo.url",
                "https://maven-central.storage-download.googleapis.com/maven2/",
            )
        }
    }
    signingConfigs {
        create("delivery") {
            storeFile = signingValue("HONGGUOTV_KEYSTORE", "storeFile")?.let { file(it) }
            storePassword = signingValue("HONGGUOTV_STORE_PASSWORD", "storePassword")
            keyAlias = signingValue("HONGGUOTV_KEY_ALIAS", "keyAlias")
            keyPassword = signingValue("HONGGUOTV_KEY_PASSWORD", "keyPassword")
        }
    }
    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug.20261129"
            manifestPlaceholders["appLabel"] = "hongguoTV"
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("delivery")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/versions/**", "META-INF/*.kotlin_module") }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1") {
        // API 23 tests use legacy graphics, without the cross-platform native renderer.
        exclude(group = "org.robolectric", module = "nativeruntime-dist-compat")
    }
    implementation("androidx.core:core:1.8.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.zxing:core:3.5.3")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Official Apache-2.0 Android SDK rebuilt from the pinned source with 16KB ELF alignment.
    implementation(openHongguoAarDependency)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    // Ed25519 verification for project-signed source-policy envelopes on Android API 21+.
    implementation("com.bloxbean.cardano:net-i2p-crypto-eddsa:0.3.1")
    if (legacyAudio) implementation(project(":decoder-ffmpeg"))
    implementation(project(":core")) { exclude(group = "org.json") }
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-datasource:1.8.0")
    implementation("androidx.media3:media3-database:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-transformer:1.8.0")
}
