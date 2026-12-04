import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release-signing secrets never live in this file. They come from android-app/keystore.properties
// (gitignored; copy keystore.properties.example) or, in CI, from ECLIPSE_* environment variables.
// With neither present, release builds still work: they are just left unsigned.
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

fun signingValue(key: String, env: String): String? =
    keystoreProps.getProperty(key)?.takeIf { it.isNotBlank() } ?: System.getenv(env)?.takeIf { it.isNotBlank() }

android {
    namespace = "app.meteorclaimer.moon"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.meteorclaimer.moon"
        minSdk = 26
        targetSdk = 34
        versionCode = 7
        versionName = "2.3.1"

        // In-app updates: the GitHub repository ("owner/name") whose releases carry Eclipse APKs.
        // Release builds check it, then verify each APK's checksum and signing key before installing.
        // Set it to "" to turn the updater off (debug builds never use it).
        buildConfigField("String", "UPDATE_REPO", "\"zunem001/meteor-wallet-claimer\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        val storePath = signingValue("storeFile", "ECLIPSE_STORE_FILE")
        if (storePath != null) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("storePassword", "ECLIPSE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "ECLIPSE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "ECLIPSE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM unit tests (android.jar only ships stubs).
    testImplementation("org.json:json:20240303")
}
