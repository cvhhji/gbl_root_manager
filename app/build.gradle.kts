import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.KeyStore
import java.security.MessageDigest

plugins {

    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.gbl.canoe.hawi"

    compileSdk = 37

    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.gbl.canoe.hawi"
        minSdk = 31
        targetSdk = 35
        versionCode = 18
        versionName = "1.0.18"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("distribution") {
            val keyPath = System.getenv("SIGNING_STORE_FILE")
            if (keyPath != null) {
                storeFile = file(keyPath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }
    buildTypes { release {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("distribution")
    } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget = JvmTarget.fromTarget("17")
        }
    }
    sourceSets["main"].assets.directories.add(layout.buildDirectory.dir("generated/payloadAssets").get().asFile.absolutePath)
    buildFeatures { compose = true; buildConfig = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

val verifyPayloads = tasks.register("verifyPayloads") {
    doLast {
        val root = layout.buildDirectory.dir("generated/payloadAssets/platforms").get().asFile
        for (platform in listOf("canoe", "hawi")) {
            check(root.resolve("$platform/manifest.json").isFile) { "Missing verified $platform payload; run make assets with both source revisions" }
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyPayloads) }

val verifyReleaseIdentity = tasks.register("verifyReleaseIdentity") {
    doLast {
        fun required(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
            ?: error("Missing release signing variable: $name")
        val keyPath = required("SIGNING_STORE_FILE")
        val store = KeyStore.getInstance("PKCS12")
        file(keyPath).inputStream().use { store.load(it, required("SIGNING_STORE_PASSWORD").toCharArray()) }
        val alias = required("SIGNING_KEY_ALIAS")
        check(store.getKey(alias, required("SIGNING_KEY_PASSWORD").toCharArray()) != null)
        val cert = store.getCertificate(alias) ?: error("Release certificate is missing")
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02x".format(it) }
        check(digest == "56c27a9fd3a7a2a79ab6c8fe58a3230473c7618e527db4dd00fbcb4b30568efc") { "Release signing identity mismatch" }
    }
}
tasks.matching { it.name == "validateSigningRelease" || it.name == "packageRelease" }.configureEach {
    dependsOn(verifyReleaseIdentity)
}
