plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 注意：这里必须显式 import。直接写 java.util.Properties 会被解析成
// Gradle 的 java 扩展（Kotlin DSL 里 `java { }` 是 SourceSet 容器），报 Unresolved reference: util。
import java.util.Properties

/**
 * 正式发布签名。
 *
 * 以前这里用的是 `signingConfigs.getByName("debug")` —— 等于用 AOSP 调试证书发版，
 * 防篡改能力约等于零，而且部分应用商店会直接拒收。现在改成专用 keystore。
 *
 * 配置在 `keystore/keystore.properties`（已在 .gitignore 里排除）。
 * **这个 keystore 必须单独备份**：一旦丢失，已经装过的用户就再也收不到
 * 「覆盖安装」的更新（签名不同，系统会拒绝安装），只能卸载重装。
 */
val keystorePropsFile = rootProject.file("keystore/keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val hasReleaseKey = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "com.littlesauce.skipad"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.littlesauce.skipad"
        minSdk = 29
        targetSdk = 35
        versionCode = 37
        versionName = "1.21.15"

        // 二次打包防护的一部分：把签名指纹编译进代码，运行时逐字比对。
        // 具体校验在 Integrity.kt，这里注入的是「期望值」。
        buildConfigField(
            "String",
            "OFFICIAL_CERT_SHA256",
            "\"a08a35dc7dfcba8e22a6210112a96367d8d46bb43a296341632b737dc574e39c\""
        )
        buildConfigField(
            "String",
            "OFFICIAL_CERT_SHA1",
            "\"749e8ba3d3aff5f506a001fceb2ac4a1dced0a73\""
        )
    }

    /**
     * clean：纯净版，不含任何测试项，日常使用
     * dev  ：调试版，带「广告靶子」自测页，包名多一个 .dev 后缀，可与纯净版共存
     */
    flavorDimensions += "edition"
    productFlavors {
        create("clean") {
            dimension = "edition"
        }
        create("dev") {
            dimension = "edition"
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("official") {
                storeFile = rootProject.file("keystore/" + keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // 两种签名方案都开：Android 11+ 校验 v2/v3，老设备走 v1
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 有正式签名就用正式签名；没有（例如别人 clone 下来）退回 debug，
            // 免得构建直接失败 —— 但那种包在自己机器上会被 Integrity 判成非官方。
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("official")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}




