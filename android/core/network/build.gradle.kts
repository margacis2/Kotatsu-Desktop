import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.margacis2.kotatsu.android.core.network"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":companionCore"))
    api(project(":android:core:common"))
    api(project(":android:core:database"))
    api(libs.okhttp)
    api(libs.okhttp.dnsoverhttps)
    api(libs.coil.compose)
    api(libs.coil.networkOkhttp)

    testImplementation(libs.kotlin.testJunit)
}
