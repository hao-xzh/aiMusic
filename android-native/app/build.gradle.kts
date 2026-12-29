import java.time.LocalDateTime

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// An opt-in local upgrade can use Pipo's existing package and signing configuration.
val threeChannelUpgrade = providers.gradleProperty("pipoThreeChannels").orNull == "true"

android {
    namespace = "app.pipo.nativeapp"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "app.pipo.nativeapp"
        minSdk = 26
        targetSdk = 36
        versionCode = 63
        versionName = "0.4.34"
        // 测试包版本号相同时靠这个区分；诊断导出头会打印它。
        buildConfigField("String", "BUILD_TIME", "\"${LocalDateTime.now().withNano(0)}\"")
        // 小米 17 Ultra（骁龙 8 Elite Gen 5）= arm64-v8a，其他架构不打入 APK 减体积
        ndk {
            abiFilters.clear()
            abiFilters.add("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("../keystore/pipo-release.jks")
            storePassword = "pipopipo"
            keyAlias = "pipo"
            keyPassword = "pipopipo"
        }
    }

    buildTypes {
        release {
            buildConfigField("boolean", "THREE_CHANNELS", threeChannelUpgrade.toString())
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            buildConfigField("boolean", "THREE_CHANNELS", "true")
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    sourceSets {
        val channels = if (threeChannelUpgrade) listOf("debug", "release") else listOf("debug")
        channels.forEach { variant ->
            getByName(variant) {
                manifest.srcFile("src/threeChannels/AndroidManifest.xml")
                java.srcDir("src/threeChannels/java")
                res.srcDir("src/threeChannels/res")
            }
        }
    }

    // 仅 arm64-v8a 一个 APK，禁掉 splits（小米 17 Ultra 不需要 universal）
    splits {
        abi {
            isEnable = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        // 已经 strip 过的 .so 二进制就别再 strip 一遍 —— 部分 NDK 27 老 .so 会报错
        jniLibs {
            // The platform media extractor executes its Python/QuickJS binaries from
            // nativeLibraryDir. arm64 runtime ELF alignment is verified at packaging.
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libpython.so", "**/libpython.zip.so", "**/libqjs.so")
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
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.10.1")
    // Mixtape 接缝窗口的人声/伴奏分离（Open-Unmix ONNX，CPU 推理）。
    // arm64 上运行时及 JNI 接口库均需 16 KB ELF 对齐。
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.11.2")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
    implementation("org.commonmark:commonmark-ext-autolink:0.24.0")
    // 与 Coil 2.7.0 内部使用的 OkHttp 版本对齐 —— 全 app 共享一份连接池(封面 / 歌词 / 天气)。
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("com.google.guava:guava:33.3.1-android")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
