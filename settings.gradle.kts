rootProject.name = "MultipazUtopia"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        // prefers a locally published snapshot (if exists)
        mavenLocal()
        google()
        mavenCentral()
        maven {
            url = uri("https://central.sonatype.com/repository/maven-snapshots/")
        }
        maven("https://jitpack.io") {
            mavenContent {
                includeGroup("com.github.yuriy-budiyev")
            }
        }
        // Koog repository for Lokalize plugin worker dependencies
        maven("https://packages.jetbrains.team/maven/p/kt/koog")
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version("0.9.0")
}

include(":shared:issuer")
include(":organizations:bank_of_utopia:backend")
include(":organizations:dmv:backend")
include(":organizations:id:backend")
include(":organizations:upay:backend")
include(":organizations:registry:backend")
include(":organizations:marketplace:backend")
include(":organizations:marketplace:frontend")
include(":organizations:marketplace:mcp")
include(":deployment")
include(":legacy:multipaz-server")
include(":legacy:multipaz-backend-server")
include(":legacy:multipaz-openid4vci")
include(":legacy:multipaz-openid4vci-server")
include(":legacy:multipaz-verifier")
include(":legacy:multipaz-verifier-server")
include(":legacy:multipaz-records")
include(":legacy:multipaz-records-server")
include(":legacy:multipaz-csa")
include(":legacy:multipaz-csa-server")
include(":legacy:multipaz-server-frontend")
include(":legacy:multipaz-server-deployment")
