plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rvc.sidebar"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.rvc.sidebar"
        minSdk = 29
        targetSdk = 35
        versionCode = 3
        versionName = "1.0.0-rc1-0.1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        aidl = true
    }
}

dependencies {
    // 仅编译引用:LSPosed 运行时提供 io.github.libxposed.api 类
    compileOnly(files("libs/libxposed-api-102.jar"))
}
