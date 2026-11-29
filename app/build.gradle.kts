plugins {
    id("com.android.application") version "9.2.0"
}

val hostLabToken = providers.gradleProperty("cemHostLabToken").orElse("").get()
require(hostLabToken.isEmpty() || hostLabToken.matches(Regex("[0-9a-f]{32}"))) {
    "cemHostLabToken must be 32 lowercase hexadecimal digits"
}

android {
    namespace = "dev.cem.probe"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    buildFeatures.buildConfig = true

    buildTypes {
        debug { buildConfigField("String", "HOST_LAB_TOKEN", "\"$hostLabToken\"") }
        release { buildConfigField("String", "HOST_LAB_TOKEN", "\"\"") }
    }

    defaultConfig {
        applicationId = "dev.cem.probe"
        minSdk = 28
        targetSdk = 36
        versionCode = 4
        versionName = "0.5.0"
    }

    testOptions.unitTests.all { it.systemProperty("cem.repoRoot", rootProject.projectDir.absolutePath) }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation("junit:junit:4.13.2")
}
