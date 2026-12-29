plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "org.cosmicide.plugins.zig"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "org.cosmicide.plugins.zig"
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("org.invokevirtual.cosmicide:ide-api:3.0.2-SNAPSHOT")
    compileOnly(kotlin("stdlib"))
    testImplementation("junit:junit:4.13.2")
}

configurations.named("implementation") {
    withDependencies {
        removeIf { it.group == "org.jetbrains.kotlin" && it.name == "kotlin-stdlib" }
    }
}
