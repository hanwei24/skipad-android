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

/**
 * 售卖版的批次盐。
 *
 * 每分发一批（比如「卖给 A 的 50 份」）换一个 salt，重新构建。
 * 卡密 = Base32(HMAC-SHA256(SECRET, SALT + "#" + 序号))，所以：
 * A 批的卡密在 B 批的包里算出来的签名对不上 → 一个卡密解不了所有分发。
 *
 * 文件 `sell.properties` 由 `tools_sell\new_batch.py` 生成，也在 .gitignore 里。
 * 没配就退化成 BATCH-DEFAULT，此时**任何批次都通用**，只适合内部试用。
 */
val sellPropsFile = rootProject.file("sell.properties")
val sellProps = Properties().apply {
    if (sellPropsFile.exists()) {
        sellPropsFile.inputStream().use { load(it) }
    }
}
val sellSalt = sellProps.getProperty("salt", "BATCH-DEFAULT-0001")

/**
 * 卡密 HMAC 密钥。只注入售卖版变体；公测版拿到的是空串，反编译也造不出卡密。
 * 这是「同一个 APK 既能免费发、又不会把售卖版的钥匙带出去」的分界线。
 */
val licenseSecret = "9f3c7a1e5b8d2460c4e8f1a35d7b9026c1d4e7f0a3b6c9d2e5f8a1b4c7d0e3f6"

/**
 * 自更新的版本清单地址（v1.24.14 起）。
 *
 * 只给**联网变体**用：清单是一份 JSON（versionCode / versionName / url / sha256 / notes），
 * APK 本体放 GitHub Release，清单放仓库 update 目录下的 json，走 raw 直链（不限流、可镜像）。
 *
 * **发版前把 OWNER/REPO 换成真实仓库**，否则应用里的「检查更新」只会静默失败。
 * 仓库必须公开：私有仓库的 raw 要 token，token 打进客户端等于公开。
 */
val updateRepo = "hanwei24/skipad-android"
val updateManifestBeta = "https://raw.githubusercontent.com/$updateRepo/main/update/latest-beta.json"
// 国内直连 raw.githubusercontent 时常被墙，所以给两条镜像：反代优先、CDN 兜底。
// 客户端按 raw → 反代 → CDN 顺序试，哪个通就用哪个（见 UpdateChecker.candidates）。
val updateManifestBetaMirrorProxy = "https://ghproxy.net/$updateManifestBeta"
val updateManifestBetaMirrorCdn = "https://cdn.jsdelivr.net/gh/$updateRepo@main/update/latest-beta.json"

android {
    namespace = "com.littlesauce.skipad"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.littlesauce.skipad"
        minSdk = 29
        targetSdk = 35
        versionCode = 59
        versionName = "1.24.14"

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

        // 售卖版开关与批次盐。免费版永远是 false / 空串，R8 会把相关分支折掉。
        buildConfigField("boolean", "SELL", "false")
        // 售卖版调试面板的总开关。只有 sellDev 变体打开它，其余一律 false。
        buildConfigField("boolean", "LICENSE_TWEAK", "false")
        // 售卖版专用：卡密密钥与批次盐。公测版留空 —— R8 顺手把整段裁掉，
        // 否则免费包里带着 SECRET，谁下载公测包都能自己给售卖版算卡密。
        buildConfigField("String", "BUILD_SALT", "\"\"")
        buildConfigField("String", "LICENSE_SECRET", "\"\"")

        // v1.24.14：自更新开关。默认关 —— 离线变体没有任何联网能力，这个值必须是 false，
        // 入口按钮也就不显示。只有 online / devOnline 在下面各自打开。
        buildConfigField("boolean", "HAS_UPDATE", "false")
        buildConfigField("String", "UPDATE_MANIFEST", "\"\"")
        buildConfigField("String", "UPDATE_MANIFEST_PROXY", "\"\"")
        buildConfigField("String", "UPDATE_MANIFEST_CDN", "\"\"")
    }

    /**
     * clean ：离线纯净版 —— 不申请网络权限，规则库随安装包走，日常使用
     * dev   ：调试版，带「广告靶子」自测页，包名多一个 .dev 后缀，可与纯净版共存
     * online：联网版 —— 多一个 INTERNET 权限，可以从社区订阅同步规则库，
     *         包名多一个 .online 后缀，与离线版共存互不干扰
     *
     * 为什么用 flavor 而不是 buildType：两个版本的**权限清单**不同。
     * 离线版的卖点是「物理上没有网络能力」，这条承诺必须落在 Manifest 上，
     * 不能只是运行时不去联网 —— 所以 online 版单独一份 manifest 覆盖。
     */
    flavorDimensions += "edition"
    productFlavors {
        create("clean") {
            dimension = "edition"
            applicationId = "com.qingkong.sky"
            buildConfigField("boolean", "ONLINE", "false")
        }
        create("dev") {
            dimension = "edition"
            applicationId = "com.qingkong.sky.dev"
            versionNameSuffix = "-dev"
            buildConfigField("boolean", "ONLINE", "false")
        }
        create("online") {
            dimension = "edition"
            applicationId = "com.qingkong.sky.online"
            versionNameSuffix = "-online"
            buildConfigField("boolean", "ONLINE", "true")
            buildConfigField("boolean", "HAS_UPDATE", "true")
            buildConfigField("String", "UPDATE_MANIFEST", "\"$updateManifestBeta\"")
            buildConfigField("String", "UPDATE_MANIFEST_PROXY", "\"$updateManifestBetaMirrorProxy\"")
            buildConfigField("String", "UPDATE_MANIFEST_CDN", "\"$updateManifestBetaMirrorCdn\"")
        }
        // v1.22.1：调试版也要分「离线 / 联网」两种。
        // 自查页（广告靶子、压测、手势自测）在 main 里，所以 devOnline 天然带着它们；
        // 这里只需要把 online 的清单与资源一起挂上，别复制一份维护两份。
        create("devOnline") {
            dimension = "edition"
            applicationId = "com.qingkong.sky.devonline"
            versionNameSuffix = "-dev-online"
            buildConfigField("boolean", "ONLINE", "true")
            // 调试联网版也带自更新：靶子机上的测试包要能自己升到新包。
            buildConfigField("boolean", "HAS_UPDATE", "true")
            buildConfigField("String", "UPDATE_MANIFEST", "\"$updateManifestBeta\"")
            buildConfigField("String", "UPDATE_MANIFEST_PROXY", "\"$updateManifestBetaMirrorProxy\"")
            buildConfigField("String", "UPDATE_MANIFEST_CDN", "\"$updateManifestBetaMirrorCdn\"")
        }
        // ── 售卖版（v1.23.0）──────────────────────────────────────────────
        // 和免费公测版的区别只有三条：要卡密、试用 7 天、更新入口整段隐藏。
        // 包名全部带 .sell / .sellonline 后缀，与免费版互不干扰，可以同机共存。
        //
        // **卡密与批次绑定**：BUILD_SALT 每个分发批次不同（见 tools_sell\new_batch.py），
        // 卡密用 HMAC(SECRET, SALT + idx) 生成，所以 A 批的卡密在 B 批的包里算出来对不上。
        // 这是「一个卡密解不了所有分发」的实现方式 —— 纯离线能做的也就是这一层，
        // 逆向 APK 就能拿到 SECRET 和 SALT，这一点在 README 里写清楚了，不做虚假承诺。
        create("sell") {
            dimension = "edition"
            applicationId = "com.qingkong.flash"
            versionNameSuffix = "-sell"
            buildConfigField("boolean", "ONLINE", "false")
            buildConfigField("boolean", "SELL", "true")
            buildConfigField("String", "BUILD_SALT", "\"$sellSalt\"")
            buildConfigField("String", "LICENSE_SECRET", "\"$licenseSecret\"")
        }
        create("sellOnline") {
            dimension = "edition"
            applicationId = "com.qingkong.flash.online"
            versionNameSuffix = "-sell-online"
            buildConfigField("boolean", "ONLINE", "true")
            buildConfigField("boolean", "SELL", "true")
            buildConfigField("String", "BUILD_SALT", "\"$sellSalt\"")
            buildConfigField("String", "LICENSE_SECRET", "\"$licenseSecret\"")
        }
        // 售卖版的调试版：除了多一个「调体验期」的调试面板，跟 sell 完全一样。
        // 卡密用的还是同一个 BUILD_SALT，所以正式版发出去的卡密在这个包里一样能激活 ——
        // 这正是它的用途：验一张卡密到底有没有效，不用动系统时间。
        create("sellDev") {
            dimension = "edition"
            applicationId = "com.qingkong.flash.dev"
            versionNameSuffix = "-sell-dev"
            buildConfigField("boolean", "ONLINE", "false")
            buildConfigField("boolean", "SELL", "true")
            buildConfigField("String", "BUILD_SALT", "\"$sellSalt\"")
            buildConfigField("String", "LICENSE_SECRET", "\"$licenseSecret\"")
            // 只有这个变体把调试面板打开；正式包里这段代码到不了（isMinifyEnabled 也会一并裁掉）
            buildConfigField("boolean", "LICENSE_TWEAK", "true")
        }

        // 售卖调试版的联网版本。矩阵对齐公测版：正式/调试 × 离线/联网 = 四格。
        create("sellDevOnline") {
            dimension = "edition"
            applicationId = "com.qingkong.flash.devonline"
            versionNameSuffix = "-sell-dev-online"
            buildConfigField("boolean", "ONLINE", "true")
            buildConfigField("boolean", "SELL", "true")
            buildConfigField("String", "BUILD_SALT", "\"$sellSalt\"")
            buildConfigField("String", "LICENSE_SECRET", "\"$licenseSecret\"")
            buildConfigField("boolean", "LICENSE_TWEAK", "true")
        }

        // 低调包名版（v1.23.2）：功能与 sell 完全一致（同 salt、同密钥），
        // 只是包名与显示名换成和「广告 / 跳过」都无关的「专注」/ com.littlesauce.quiet。
        // 有些广告 SDK 会拿包名做粗筛，名字本身就是个信号，这里给它一个干净的名字。
        create("quiet") {
            dimension = "edition"
            applicationId = "com.littlesauce.quiet"
            versionNameSuffix = "-q"
            buildConfigField("boolean", "ONLINE", "false")
            buildConfigField("boolean", "SELL", "true")
            buildConfigField("String", "BUILD_SALT", "\"$sellSalt\"")
            buildConfigField("String", "LICENSE_SECRET", "\"$licenseSecret\"")
        }
    }

    sourceSets {
        // devOnline 复用 online 的 INTERNET 权限清单。
        // 故意**不共享** src/online/res：AGP 会把 flavor 目录当约定资源目录，
        // 再显式加一遍同一份会报 `Duplicate resources`，所以字符串在 src/devonline/res 里另存一份。
        getByName("devOnline") {
            manifest.srcFile("src/online/AndroidManifest.xml")
        }
        // 售卖版同样：联网的两个都用 online 的权限清单，资源各自一份。
        getByName("sellOnline") {
            manifest.srcFile("src/online/AndroidManifest.xml")
        }
        getByName("sellDevOnline") {
            manifest.srcFile("src/online/AndroidManifest.xml")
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

/*
 * 售卖版 salt 门禁。
 *
 * salt 只存在于根目录 sell.properties。文件丢了 / 被人挪走，getProperty 会静默退化成
 * BATCH-DEFAULT-0001 —— 包照样能构建出来，但已经卖出去的卡密在这台机器上算出来的签名
 * 全部对不上，等于把整批货做成废包。这类错误发现得越晚越贵，所以在配置阶段就拦下来。
 */
if (sellSalt == "BATCH-DEFAULT-0001" &&
    gradle.startParameter.taskNames.any { it.contains("Sell", ignoreCase = true) }
) {
    throw GradleException(
        "sell.properties 缺失或没填 salt（当前是 BATCH-DEFAULT-0001）。\n" +
        "构建售卖版会产出废包：已售卡密将全部无法激活。\n" +
        "把 sell.properties 放回 SkipAd/ 根目录，或运行 python tools_sell/new_batch.py --show 核对。"
    )
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}

/**
 * RuleLab 词表层门禁。
 *
 * 词表是这一版最容易被改坏的东西：多收一个「领取」就会去点支付按钮。
 * 所以把 rulelab.py（覆盖率 >= 85%、误报 0）挂到 preBuild 上，
 * 不达标直接让构建失败，而不是等到真机上误点才发现。
 *
 * python 路径从 local.properties 的 `rulelab.python` 取（本机专用文件，不进版本库）；
 * 没配或者脚本不在，就跳过 —— 别人 clone 下来不该因为缺 python 构建不了。
 */
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}
val ruleLabPython = localProps.getProperty("rulelab.python")
val ruleLabScript = rootProject.projectDir.parentFile
    .resolve("tools_compile/rulelab.py")

tasks.register<Exec>("ruleLab") {
    group = "verification"
    description = "词表层门禁：正样本覆盖率与误报率不达标就让构建失败"
    onlyIf { !ruleLabPython.isNullOrBlank() && ruleLabScript.exists() }
    workingDir = ruleLabScript.parentFile
    commandLine(ruleLabPython ?: "python", ruleLabScript.name)
    isIgnoreExitValue = false
}

tasks.named("preBuild") { dependsOn("ruleLab") }




