import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {


    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.zaomi.efimanager"


    compileSdk = 37


    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.zaomi.efimanager"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.01"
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
        isMinifyEnabled = false
        if (System.getenv("SIGNING_STORE_FILE") != null) signingConfig = signingConfigs.getByName("distribution")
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
    buildFeatures { compose = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")

    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

val verifyPayloads by tasks.registering {
    doLast {
        val root = layout.buildDirectory.dir("generated/payloadAssets/platforms").get().asFile
        for (platform in listOf("canoe", "hawi")) {
            check(root.resolve("$platform/manifest.json").isFile) { "Missing verified $platform payload; run make assets with both source revisions" }
        }
    }
}
tasks.named("preBuild").configure { dependsOn(verifyPayloads) }
