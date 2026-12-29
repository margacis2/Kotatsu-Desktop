import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidLibrary)
}

android {
    namespace = "com.margacis2.kotatsu.android.core.reader"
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
    implementation(project(":android:core:parser"))
    implementation(project(":android:core:downloads"))
    implementation(project(":android:core:ai"))

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutinesAndroid)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.testJunit)
}
