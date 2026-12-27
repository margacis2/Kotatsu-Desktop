rootProject.name = "KotatsuDesktop"

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        maven("https://jitpack.io")
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

include(":companionCore")
include(":desktopApp")
include(":shared")

include(":android:core:common")
include(":android:core:design")
include(":android:core:database")
include(":android:core:network")
include(":android:core:parser")
include(":android:core:downloads")
include(":android:core:sync")
include(":android:core:ai")
include(":android:core:reader")

include(":android:feature:home")
include(":android:feature:discovery")
include(":android:feature:search")
include(":android:feature:manga-details")
include(":android:feature:library")
include(":android:feature:history")
include(":android:feature:downloads")
include(":android:feature:bookmarks")
include(":android:feature:categories")
include(":android:feature:devices")
include(":android:feature:ai")
include(":android:feature:settings")
include(":android:feature:reader")
include(":android:app")
