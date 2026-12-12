plugins {
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.nasahacker.convertit"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.nasahacker.convertit"
        if (providers.gradleProperty("convertitUnifiedArm64").orNull == "true") {
            ndk { abiFilters.add("arm64-v8a") }
        }
        minSdk = if (providers.gradleProperty("convertitVulkan").orNull == "true" || providers.gradleProperty("convertitQnn").orNull == "true") 24 else 21
        targetSdk = 34
        versionCode = 8
        versionName = if (providers.gradleProperty("convertitQnn").orNull == "true") "1.0.7-qnn252-experimental" else "1.0.7-beta"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // QNN/FastRPC requires a filesystem native-library directory on some devices.
    // Keep ELF 16 KiB checks regardless of ZIP compression/extraction mode.
    packaging { jniLibs { useLegacyPackaging = providers.gradleProperty("convertitQnn").orNull == "true" } }
    buildFeatures { viewBinding = true; compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = JavaVersion.VERSION_11.toString()
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3:1.4.0-alpha18")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.foundation:foundation")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.livedata.ktx)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.nasacircleimageview)
}
