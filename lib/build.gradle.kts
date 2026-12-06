plugins {
    id("java-library")
    alias(libs.plugins.kotlin.jvm)
    id("MyProjectPlugin")
}

dependencies {
    api(libs.commons.math3)
    implementation(libs.guava)
}

kotlin {
    jvmToolchain(25)
}
