plugins {
    alias(libs.plugins.kotlin.jvm)
    id("java-gradle-plugin")
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(gradleApi())
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("test.kotlin.version", libs.versions.kotlin.get())
}

gradlePlugin {
    plugins {
        create("MyProjectPlugin") {
            id = "MyProjectPlugin"
            implementationClass = "my.plugins.MyProjectPlugin"
        }
    }
}