import androidx.build.gradle.gcpbuildcache.GcpBuildCache

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("androidx.build.gradle.gcpbuildcache") version "1.0.2"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

val gcpProject = providers.environmentVariable("GCP_PROJECT").orNull?.takeIf { it.isNotBlank() }
val gcpBucket = providers.environmentVariable("GCP_BUCKET").orNull?.takeIf { it.isNotBlank() }

if (gcpProject != null && gcpBucket != null) {
    buildCache {
        remote(GcpBuildCache::class) {
            projectId = gcpProject
            bucketName = gcpBucket
            isPush = true
        }
    }
}

rootProject.name = "worker-cache"
include("lib")

includeBuild("my-plugins")
