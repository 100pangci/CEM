import java.io.File
import java.util.Properties

plugins {
    id("com.android.application") version "9.2.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21"
}

val hostLabToken = providers.gradleProperty("cemHostLabToken").orElse("").get()
require(hostLabToken.isEmpty() || hostLabToken.matches(Regex("[0-9a-f]{32}"))) {
    "cemHostLabToken must be 32 lowercase hexadecimal digits"
}

val cdpLab = providers.gradleProperty("cemCdpLab").orElse("false").get()
require(cdpLab == "true" || cdpLab == "false") {
    "cemCdpLab must be true or false"
}

// Experimental: module-side execution of installed CEM content scripts in ordinary Chrome tabs.
// Only a debug build may enable it; release keeps it compiled out of the capability gate.
val chromeExecLab = providers.gradleProperty("cemChromeExecLab").orElse("false").get().toBooleanStrict()

val isolatedSmoke = providers.gradleProperty("cemIsolatedSmoke").orElse("false").get().toBooleanStrict()
require(!isolatedSmoke || (hostLabToken.isEmpty() && cdpLab == "false")) {
    "cemIsolatedSmoke cannot enable Chrome host labs"
}
val quickJsWorker = providers.gradleProperty("cemQuickJsWorker").orElse("false").get().toBooleanStrict()

// Lab only: make the host resolver ignore the audited catalog so the Adaptive Hook Engine must
// rediscover every anchor structurally from the real installed DEX. Never enabled in release.
val adaptedOnly = providers.gradleProperty("cemAdaptedOnly").orElse("false").get().toBooleanStrict()

val cemSigningPropertiesFile = File(System.getProperty("user.home"), ".config/cem/signing.properties")
val cemSigningProperties = Properties().apply {
    if (cemSigningPropertiesFile.isFile) cemSigningPropertiesFile.inputStream().use { load(it) }
}
val usePersistentCemSigning = cemSigningPropertiesFile.isFile
require(usePersistentCemSigning || providers.environmentVariable("CI").isPresent) {
    "Create the user-local CEM signing configuration at ${cemSigningPropertiesFile.absolutePath}"
}
fun cemSigningValue(name: String): String =
    cemSigningProperties.getProperty(name)?.takeIf { it.isNotBlank() }
        ?: error("Missing '$name' in the user-local CEM signing configuration")
if (usePersistentCemSigning) {
    val keystore = File(cemSigningValue("storeFile"))
    require(keystore.isAbsolute && keystore.isFile) { "Configured CEM development keystore is unavailable" }
    require(cemSigningValue("storePassword").isNotEmpty())
    require(cemSigningValue("keyAlias").isNotEmpty())
    require(cemSigningValue("keyPassword").isNotEmpty())
}

android {
    namespace = "dev.cem.probe"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"
    if (usePersistentCemSigning) {
        signingConfigs {
            create("cemDevelopment") {
                storeFile = File(cemSigningValue("storeFile"))
                storePassword = cemSigningValue("storePassword")
                keyAlias = cemSigningValue("keyAlias")
                keyPassword = cemSigningValue("keyPassword")
            }
        }
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        debug {
            if (usePersistentCemSigning) signingConfig = signingConfigs.getByName("cemDevelopment")
            buildConfigField("String", "HOST_LAB_TOKEN", "\"$hostLabToken\"")
            buildConfigField("boolean", "CDP_LAB", cdpLab)
            buildConfigField("boolean", "CHROME_EXEC_LAB", chromeExecLab.toString())
            buildConfigField("boolean", "CEM_QUICKJS_WORKER", quickJsWorker.toString())
            buildConfigField("boolean", "CEM_ADAPTED_ONLY", adaptedOnly.toString())
        }
        release {
            buildConfigField("String", "HOST_LAB_TOKEN", "\"\"")
            buildConfigField("boolean", "CDP_LAB", "false")
            buildConfigField("boolean", "CHROME_EXEC_LAB", "false")
            buildConfigField("boolean", "CEM_QUICKJS_WORKER", "false")
            buildConfigField("boolean", "CEM_ADAPTED_ONLY", "false")
        }
        if (isolatedSmoke) {
            create("deviceSmoke") {
                initWith(getByName("debug"))
                applicationIdSuffix = ".smoke"
                matchingFallbacks += "debug"
            }
        }
    }
    if (isolatedSmoke) testBuildType = "deviceSmoke"

    defaultConfig {
        applicationId = "dev.cem.probe"
        minSdk = 28
        targetSdk = 36
        versionCode = 7
        versionName = "0.8.0"
        testInstrumentationRunner = "dev.cem.tests.InstallationSmoke"

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    testOptions.unitTests.all { test ->
        test.systemProperty("cem.repoRoot", rootProject.projectDir.absolutePath)
        if (test.name == "testDebugUnitTest") {
            val report = layout.buildDirectory.file("reports/cem/compatibility.json")
            test.outputs.file(report)
            test.systemProperty("cem.compatibilityReport", report.get().asFile.absolutePath)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

if (isolatedSmoke) {
    androidComponents.onVariants(androidComponents.selector().withBuildType("deviceSmoke")) { variant ->
        variant.packaging.resources.excludes.add("META-INF/xposed/**")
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
