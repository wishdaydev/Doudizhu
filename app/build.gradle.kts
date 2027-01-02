// App 模块构建配置
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.doudizhu.game"
    compileSdk = 34

    // AGP 8 起 BuildConfig 默认关闭，显式开启以便备份文件写入 appVersion
    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.doudizhu.game"
        minSdk = 24          // 兼容 Android 7.0
        targetSdk = 34
        // 版本名称单一来源：仓库根目录 version.properties 的 VERSION_NAME（手工维护 X.Y.Z）。
        // versionCode 全自动生成，默认取构建时 Unix 秒时间戳，仅用于系统安装升级判断。
        // 调试时仍可用 -PappVersionName / -PappVersionCode 临时覆盖。
        val versionFile = rootProject.file("version.properties")
        check(versionFile.exists()) { "缺少版本文件：${versionFile.absolutePath}" }
        val versionProps = Properties().apply {
            versionFile.inputStream().use { load(it) }
        }
        val fileVersionName = versionProps.getProperty("VERSION_NAME", "").trim()
        require(Regex("""^\d+\.\d+\.\d+$""").matches(fileVersionName)) {
            "version.properties 中的 VERSION_NAME 必须是 X.Y.Z 格式，当前为: $fileVersionName"
        }
        val appVersionName = (project.findProperty("appVersionName") as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() } ?: fileVersionName
        require(Regex("""^\d+\.\d+\.\d+$""").matches(appVersionName)) {
            "版本名称必须是 X.Y.Z 格式，当前为: $appVersionName"
        }
        val appVersionCode = (project.findProperty("appVersionCode") as? String)?.toIntOrNull()
            ?: (System.currentTimeMillis() / 1000L).toInt()
        versionCode = appVersionCode
        versionName = appVersionName
    }

    // 固定 debug 签名：使用入库的 debug.keystore，使本地与 CI 产出同签名 APK，
    // 解决"CI 包覆盖安装时与已安装包签名冲突"的问题。debug 密钥不含发布敏感性，可安全入库。
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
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

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
}
