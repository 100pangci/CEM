plugins {
    id("com.android.application") version "9.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
}

val hostLabToken = providers.gradleProperty("cemHostLabToken").orElse("").get()
require(hostLabToken.isEmpty() || hostLabToken.matches(Regex("[0-9a-f]{32}"))) {
    "cemHostLabToken must be 32 lowercase hexadecimal digits"
}

android {
    namespace = "dev.cem.probe"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        debug { buildConfigField("String", "HOST_LAB_TOKEN", "\"$hostLabToken\"") }
        release { buildConfigField("String", "HOST_LAB_TOKEN", "\"\"") }
    }

    defaultConfig {
        applicationId = "dev.cem.probe"
        minSdk = 28
        targetSdk = 36
        versionCode = 5
        versionName = "0.6.0"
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

    val composeBom = platform("androidx.compose:compose-bom:2025.09.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    testImplementation("junit:junit:4.13.2")
}
