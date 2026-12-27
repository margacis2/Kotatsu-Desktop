plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    kotlin("plugin.serialization") version "2.5.0"
}

kotlin {
    jvm()
    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        jvmMain.dependencies {
            api(project(":companionCore"))
            // Kotatsu-Redo Parsers Library (pulls the latest master snapshot from JitPack)
            api("com.github.Kotatsu-Redo:kotatsu-parsers-redo:e3c7c00ce8")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
            // Required runtime libraries used by MangaLoaderContext & parsers on Desktop JVM
            implementation("com.squareup.okhttp3:okhttp:5.5.1")
            implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.5.1")
            implementation("org.jsoup:jsoup:1.24.1")
            implementation("org.json:json:20261213")
            implementation("org.xerial:sqlite-jdbc:3.49.1.0")
            implementation("com.github.junrar:junrar:7.5.5")
            implementation("org.apache.commons:commons-compress:1.28.0")
            implementation("org.tukaani:xz:1.10")
            implementation("org.apache.pdfbox:pdfbox:3.0.7")
            implementation("org.sejda.imageio:webp-imageio:0.1.6")
            compileOnly("com.microsoft.onnxruntime:onnxruntime:1.32.0")


        }
    }
}

configurations.matching { it.name.endsWith("RuntimeClasspath", ignoreCase = true) }.all {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime")
}
