plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// S8-W2 (gate 0020): CI-preview native-engine staging. When the property
// is set (the `android-native-engine` preview job stages a jniLibs dir
// with libvdm_jni.so built for arm64-v8a), it is added as a jniLibs
// source dir. WITHOUT the property — the byte-identical android-frontend
// job and the frozen release.yml android job — plain gradle needs ZERO
// Rust toolchain and builds the same engine-less APK (local mode then
// fails loudly at System.loadLibrary: the documented honest boundary;
// the release-packaging decision is the owner-gated v1.2.0 promotion's).
providers.gradleProperty("vdmNativeLibDir").orNull?.let { dir ->
    println("vdmNativeLibDir staging: $dir")
}

android {
    namespace = "com.velocitydm.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.velocitydm.android"
        minSdk = 26
        targetSdk = 34
        // FROZEN with the v1.0.0-family releases (gate 0005): the S12-e
        // restructure is UI-only; the Android promotion gate owns any bump.
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    // One universal APK: the release ships a single `velocitydm-<ver>-android.apk`
    // and per-ABI split `versionCodeOverrides` are not part of the AGP DSL.
    sourceSets {
        // S8-W2: inert without -PvdmNativeLibDir (see the comment above the
        // android block); the preview job points it at a staged jniLibs dir.
        providers.gradleProperty("vdmNativeLibDir").orNull?.let { dir ->
            getByName("main").jniLibs.srcDir(file(dir))
        }
    }
}

dependencies {
    // S12-e: Android View-based Material 3 (MDC) — the Compose BOM stack is gone.
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.material)
    implementation(libs.kotlinx.coroutines.android)
}
