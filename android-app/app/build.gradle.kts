plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "com.ncmd.downloader"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.ncmd.downloader"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // Chaquopy Python 运行时为原生组件，需显式声明 ABI。
        // Python 3.12+ 仅支持 64 位：arm64-v8a 覆盖真机，x86_64 用于模拟器/少数 x86 设备。
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // 签名：默认使用仓库内自带的测试签名（保证 GitHub Releases 各版本签名一致，可覆盖安装）。
    // 正式签名可通过环境变量覆盖（CI 用 secrets 注入）：
    //   NCMD_KEYSTORE_FILE / NCMD_KEYSTORE_PASSWORD / NCMD_KEY_ALIAS / NCMD_KEY_PASSWORD
    signingConfigs {
        create("ncmd") {
            val externalKeystore = System.getenv("NCMD_KEYSTORE_FILE")
            if (!externalKeystore.isNullOrBlank()) {
                storeFile = file(externalKeystore)
                storePassword = System.getenv("NCMD_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("NCMD_KEY_ALIAS").orEmpty()
                keyPassword = System.getenv("NCMD_KEY_PASSWORD").orEmpty()
            } else {
                storeFile = file("signing/ncmd-test.jks")
                storePassword = "ncmdtest123"
                keyAlias = "ncmd"
                keyPassword = "ncmdtest123"
            }
        }
    }
    val ncmdSigning = signingConfigs.getByName("ncmd")

    buildTypes {
        debug {
            applicationIdSuffix = ""
            isMinifyEnabled = false
            isDebuggable = true
            signingConfig = ncmdSigning
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = ncmdSigning
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xjvm-default=all")
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.14"
        pip {
            // pyncm 的必需依赖
            install("requests>=2.32.5")
            // pyncm 的可选依赖（缺少会导致功能缺失：音频标签等）
            install("mutagen>=1.47.0")
            install("tqdm>=4.66.0")
            install("coloredlogs>=15.0.1")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
