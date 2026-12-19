plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.ayushkataria.bikeryde"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.ayushkataria.bikeryde"
        minSdk = 24
        targetSdk = 37
        // The only place the version is set. Pushing a new MAJOR.MINOR.PATCH to main publishes a
        // release (.github/workflows/release.yml, which reads this line).
        versionName = "0.5.1"
        // 1.2.3 -> 10203, so it always increases with versionName (minor and patch stay below 100).
        versionCode = versionName!!.split(".").map(String::toInt)
            .let { (major, minor, patch) -> major * 10_000 + minor * 100 + patch }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Set by the release workflow. Without it, release builds are left unsigned.
    val releaseKeystore = providers.environmentVariable("RELEASE_KEYSTORE_FILE").orNull
    if (releaseKeystore != null) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = providers.environmentVariable("RELEASE_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").get()
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            // Phones only: the map library for the x86 processors of emulators would add 27 MB.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            optimization {
                enable = false
            }
        }
    }
    // Compresses the map library inside the APK, for a smaller download.
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.play.services.location)
    implementation(libs.play.services.base)
    implementation(libs.mlkit.subject.segmentation)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.navigation.fragment.ktx)
    implementation(libs.androidx.navigation.ui.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.maplibre)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    // Unit tests only get stubs of the org.json classes that Android ships.
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}