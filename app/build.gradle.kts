plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.justvivek.phoneagent"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.github.justvivek.phoneagent"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
    }

    // Release signing. The key and its passwords come from your own
    // ~/.gradle/gradle.properties (phoneagent.storeFile, phoneagent.storePassword,
    // phoneagent.keyAlias, phoneagent.keyPassword), never from this repository.
    // Without them, release builds are simply left unsigned.
    val releaseStore = providers.gradleProperty("phoneagent.storeFile").orNull
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = providers.gradleProperty("phoneagent.storePassword").get()
                keyAlias = providers.gradleProperty("phoneagent.keyAlias").get()
                keyPassword = providers.gradleProperty("phoneagent.keyPassword").get()
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = true
            }
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
