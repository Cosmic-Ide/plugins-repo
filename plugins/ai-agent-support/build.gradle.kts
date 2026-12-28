plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlinx.serialization)
}

android {
    namespace = "org.cosmicide.plugins.ai"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "org.cosmicide.plugins.ai"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo.include = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "environment"
    productFlavors {
        create("dev") {
            dimension = "environment"
        }
        create("prod") {
            dimension = "environment"
            isDefault = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    compileOnly("org.invokevirtual.cosmicide:ide-api:3.0.1-SNAPSHOT")
    compileOnly(files("../../../Cosmic-IDE/core/editor/build/outputs/aar/editor-debug.aar"))
    compileOnly(kotlin("stdlib"))
    compileOnly("androidx.activity:activity-compose:1.13.0")
    compileOnly("androidx.compose.material3:material3:1.5.0-beta02")
    compileOnly("androidx.compose.material:material-icons-core:1.7.8")
    compileOnly("io.ktor:ktor-client-core:3.6.1")
    compileOnly("io.ktor:ktor-client-cio:3.6.1")
    compileOnly("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.invokevirtual.cosmicide:ide-api:3.0.1-SNAPSHOT")
    testImplementation(files("../../../Cosmic-IDE/core/editor/build/outputs/aar/editor-debug.aar"))
    testImplementation("io.ktor:ktor-client-core:3.6.1")
    testImplementation("io.ktor:ktor-client-mock:3.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

configurations.named("implementation") {
    withDependencies {
        removeIf {
            it.group == "org.jetbrains.kotlin" && it.name == "kotlin-stdlib"
        }
    }
}
