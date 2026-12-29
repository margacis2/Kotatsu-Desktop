import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.margacis2.kotatsu.android.core.sync"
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
    implementation(project(":android:core:database"))
    implementation(project(":android:core:network"))
    implementation(project(":android:core:downloads"))

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serializationJson)
    implementation(libs.kotlinx.coroutinesAndroid)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtimeKtx)
}
