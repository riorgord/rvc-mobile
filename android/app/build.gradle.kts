import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

android {
    namespace = "com.rvc.app"
    compileSdk = 37
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.rvc.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 11
        versionName = "1.0.0-rc3"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            // keystore.properties 在 android/ 下(gitignore,不入库)
            val props = Properties().apply {
                val f = rootProject.file("keystore.properties")
                if (f.exists()) f.inputStream().use { load(it) }
            }
            storeFile = file(props.getProperty("storeFile"))
            storePassword = props.getProperty("storePassword")
            keyAlias = props.getProperty("keyAlias")
            keyPassword = props.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // QNN 的 so 需要真实落盘文件(dlopen + ADSP_LIBRARY_PATH 找 skel),
    // 关闭压缩打包模式(so 仅 ~23MB,无负担)
    packaging {
        jniLibs {
            useLegacyPackaging = true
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
        compose = true
        aidl = true
    }
}

// Chaquopy 17+ 顶层扩展(16→17:AGP 8.13 支持,Python 3.11 保留)
// Python 解释器路径:优先读环境变量 RVC_BUILD_PYTHON(避免个人绝对路径入库);
// 未设置时让 Chaquopy 走 PATH 里的 python。
chaquopy {
    defaultConfig {
        buildPython(System.getenv("RVC_BUILD_PYTHON") ?: "python")
        version = "3.11"
        pip {
            install("numpy")
        }
    }
}

dependencies {
    // Compose 运行时(Compose Multiplatform 的 androidx 映射,由 Miuix 传递依赖带入,
    // 这里显式声明 android 平台变体)
    implementation("androidx.activity:activity-compose:1.9.3")
    // ViewModel(Compose 集成:viewModel() + collectAsStateWithLifecycle 等)
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // Miuix 0.9.3 Overlay 组件(OverlayDialog 等)内部 NavigationBackHandler 依赖
    // LocalNavigationEventDispatcherOwner;显式声明以在根组件提供(版本与 miuix 传递一致)
    implementation("androidx.navigationevent:navigationevent-compose:1.1.2")

    // Miuix(HyperOS 风格组件库,Apache-2.0)
    // 0.9.3 = Compose 1.11,需 compileSdk 37 + AGP 8.9.1+;0.9.4 需 AGP 9.1+(Chaquopy 17 上限内选 0.9.3)
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.3")
    implementation("top.yukonga.miuix.kmp:miuix-icons-android:0.9.3")

    // 官方 Shizuku：默认虚拟麦机架通过其 provider 绑定/请求授权/拉起 root helper
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.annotation:annotation:1.7.1")
}
