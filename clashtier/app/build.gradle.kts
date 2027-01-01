plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.clashtier.app"
    compileSdk = 34
    // 与 scripts/build-libzt.sh / core/build.sh 使用的 NDK 保持一致（r26d）
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "io.clashtier.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 7
        versionName = "1.0.6"

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    // 三个按 ABI 拆分的发布变体，共用同一 applicationId / 应用名，每个包只含一种 ABI 的库：
    //   arm64 -> 仅 arm64-v8a    （64 位 ARM 手机）
    //   armv7 -> 仅 armeabi-v7a  （32 位 ARM 老设备）
    //   x86   -> 仅 x86（32 位） （x86 模拟器）
    // 每个 ABI 的 libclash.so / libzt.so 需先由 core/build.sh 与 scripts/build-libzt.sh 生成到 jniLibs/<abi>/，
    // libztbridge.so 由 externalNativeBuild 在构建时按 flavor 的 abiFilters 编译。
    flavorDimensions += "abi"
    productFlavors {
        create("arm64") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("armv7") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("armeabi-v7a")
            }
        }
        create("x86") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("x86")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildTypes {
        release {
            // 1.0.1：开启 R8 压缩（dex 7.7 MB → 约 1.5 MB）与资源压缩，APK 明显变小
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 本机自用：沿用 debug 签名（与 1.0.0 安装的包同签名，覆盖安装无需卸载）
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging {
        jniLibs {
            // false = 16KB 页对齐、不压缩存放 .so（manifest 自动带 extractNativeLibs="false"）：
            // 安装时不把 .so 解压到 /data，启动/加载/升级都可直接 mmap 原文件，运行更快、不占双份磁盘。
            // 代价是 APK 体积显著增大（libclash.so 约 75~80 MB/ABI，三个 ABI 的 universal 包会超过 200 MB）。
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Clash 配置的结构化读写（注入 socks5 出站 / 规则 / DNS）
    implementation("org.yaml:snakeyaml:2.2")

    testImplementation("junit:junit:4.13.2")
}
