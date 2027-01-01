import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val feedbackEndpoint = (localProps.getProperty("feedback.endpoint")
    ?: System.getenv("KOTATSU_FEEDBACK_ENDPOINT")
    ?: "").trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.margacis2.kotatsu.companion"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.margacis2.kotatsuredofork.companion"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "1.0.5"
        buildConfigField("String", "FEEDBACK_ENDPOINT", "\"$feedbackEndpoint\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = !project.hasProperty("buildAab")
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    bundle {
        abi { enableSplit = true }
        density { enableSplit = true }
        language { enableSplit = true }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/notice.txt",
                "META-INF/INDEX.LIST",
                "META-INF/*.kotlin_module"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":companionCore"))
    implementation(project(":android:core:common"))
    implementation(project(":android:core:design"))
    implementation(project(":android:core:database"))
    implementation(project(":android:core:network"))
    implementation(project(":android:core:parser"))
    implementation(project(":android:core:downloads"))
    implementation(project(":android:core:sync"))
    implementation(project(":android:core:ai"))
    implementation(project(":android:core:reader"))

    implementation(project(":android:feature:home"))
    implementation(project(":android:feature:discovery"))
    implementation(project(":android:feature:search"))
    implementation(project(":android:feature:manga-details"))
    implementation(project(":android:feature:reader"))
    implementation(project(":android:feature:library"))
    implementation(project(":android:feature:history"))
    implementation(project(":android:feature:downloads"))
    implementation(project(":android:feature:bookmarks"))
    implementation(project(":android:feature:categories"))
    implementation(project(":android:feature:devices"))
    implementation(project(":android:feature:ai"))
    implementation(project(":android:feature:settings"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.work.runtimeKtx)
    implementation(libs.kotlinx.serializationJson)
    implementation(libs.kotlinx.coroutinesAndroid)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.kotlinx.coroutinesTest)
}
