plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.remotelink.host"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.remotelink.host"
        minSdk = 29
        targetSdk = 35
        versionCode = 8
        versionName = "1.7.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        resourceConfigurations += listOf("en")

        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"northern-buttress-tf38q\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"AIzaSyDmqqvQZ9DPfuXxiQBh9VSTUnc3_BQBsro\"")
        buildConfigField("String", "FIREBASE_APP_ID", "\"1:970215792681:web:2898c9bf05d9611c477c38\"")
        buildConfigField("String", "FIREBASE_STORAGE_BUCKET", "\"northern-buttress-tf38q.firebasestorage.app\"")
        buildConfigField("String", "FIREBASE_SENDER_ID", "\"970215792681\"")
        buildConfigField(
            "String",
            "FIRESTORE_DATABASE_ID",
            "\"ai-studio-d6f3ca3d-a816-42a4-acd6-0f632ed77283\""
        )
        buildConfigField(
            "String",
            "ICE_CONFIG_ENDPOINT",
            "\"https://ais-pre-6shph5e6qvmwbqlt5amrcn-46001896443.asia-east1.run.app/api/ice-servers\""
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // Firebase Auth (Anonymous) & Cloud Firestore
    implementation(platform("com.google.firebase:firebase-bom:33.6.0"))
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")

    // WebRTC for Android (MediaProjection ScreenCapturer + Audio + DataChannel)
    implementation("io.getstream:stream-webrtc-android:1.2.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
}
