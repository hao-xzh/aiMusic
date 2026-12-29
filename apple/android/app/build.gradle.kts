plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "app.pipo.flutter.preview"
    compileSdk = flutter.compileSdkVersion
    ndkVersion = "29.0.14206865"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = JavaVersion.VERSION_17.toString()
    }

    defaultConfig {
        applicationId = "app.pipo.flutter.preview"
        minSdk = 26
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }
    sourceSets.getByName("main").jniLibs.srcDir("../../build/pipo_android/jniLibs")
    buildTypes {
        // Flutter sets filters on the build types. The preview bridge is arm64 only.
        configureEach {
            ndk.abiFilters.clear()
            ndk.abiFilters.add("arm64-v8a")
        }
        release {
            // An AOT preview that installs alongside the native Android app.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

flutter {
    source = "../.."
}

// Include only the existing QR login implementation, not the native app's source tree.
val qqQrLogin = file(
    "../../../android-native/app/src/main/java/app/pipo/nativeapp/data/qqnative/QqHttpQrLogin.kt",
)
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name in setOf("compileDebugKotlin", "compileProfileKotlin", "compileReleaseKotlin")) {
        source(qqQrLogin)
    }
}

// The package's old prebuilt arm64 binary only supports 4 KiB pages. Keep
// the same Dart C API and use the runtime already used by Pipo on Android.
val ort = project(":onnxruntime")
ort.pluginManager.withPlugin("com.android.library") {
    ort.extensions.configure<com.android.build.api.dsl.LibraryExtension> {
        sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
    }
}
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
}
