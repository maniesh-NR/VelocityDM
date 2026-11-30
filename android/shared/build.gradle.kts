plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

// S12-e shared Kotlin module (Kotlin Multiplatform):
//
//   commonMain  pure, platform-independent logic — the Md3 token-engine
//               port (goldens asserted against the checked-in Rust-generated
//               md3-tokens-baseline.json), formatting, URL/filename
//               sanitization, task models on String paths. (S8-W2: the
//               Kotlin download-engine math — RangePool/TokenBucket/Vdmctl
//               — was RETIRED with SegmentEngine; the local engine is the
//               shared Rust core via vdm-jni.)
//   jvmCommon   custom intermediate source set shared by BOTH JVM-family
//               targets (android + jvm): the NativeEngine orchestration
//               (VdmNative JNI skin, 200 ms poll, in-place merge) and the
//               remote/ LAN client stack. Every platform-divergent seam
//               lives behind this boundary, so :shared:jvmTest compiles
//               and runs the common tests on the host JVM — and a future
//               non-JVM target adds one actual set.
//   androidMain / jvmMain   target glue (both thin; the JVM code is in
//               jvmCommon).

kotlin {
    androidTarget {
        compilations.all {
            compilerOptions.configure {
                jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            }
        }
    }
    jvm()

    sourceSets {
        val jvmCommon by creating {
            dependsOn(commonMain.get())
        }
        val androidMain by getting {
            dependsOn(jvmCommon)
        }
        val jvmMain by getting {
            dependsOn(jvmCommon)
        }

        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmCommon.dependencies {
            implementation(libs.okhttp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    namespace = "com.velocitydm.shared"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
