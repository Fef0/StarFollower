plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.starfollower"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.starfollower"
        minSdk = 29
        targetSdk = 37
        versionCode = 3
        versionName = "0.2.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    // Release key from ~/.gradle/gradle.properties (starfollower.keystore, .keystore.password,
    // .key.alias), never from the repository. Without it, release builds use the debug key.
    val releaseKeystore = providers.gradleProperty("starfollower.keystore").orNull
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = providers.gradleProperty("starfollower.keystore.password").get()
                keyAlias = providers.gradleProperty("starfollower.key.alias").getOrElse("starfollower")
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Models are memory-mapped by LiteRT, so they must be stored uncompressed.
        noCompress += "tflite"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Same budget as android:largeHeap on the phone, so memory regressions fail here first.
        unitTests.all { it.maxHeapSize = "512m" }
    }
}

// LiteRT's optional Play "AI pack" model delivery is not used (models are side-loaded).
configurations.configureEach {
    exclude(group = "com.google.android.play", module = "asset-delivery")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.exifinterface)
    // A transitive dependency drags in fragment 1.1.0, which breaks the Activity Result API.
    implementation(libs.androidx.fragment)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)

    // LiteRT (TensorFlow Lite successor) for optional neural enhancers (denoise, sky segmentation).
    implementation(libs.litert)
    implementation(libs.litert.gpu)

    testImplementation(libs.junit)
}
