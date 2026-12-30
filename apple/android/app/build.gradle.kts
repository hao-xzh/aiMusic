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

// The package's old prebuilt arm64 binary only supports 4 KiB pages. Keep
// the same Dart C API and use the runtime already used by Pipo on Android.
val ort = project(":onnxruntime")
ort.pluginManager.withPlugin("com.android.library") {
    ort.extensions.configure<com.android.build.api.dsl.LibraryExtension> {
        sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
    }
}
dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.23.2")
}

// Keep just_audio's player and channel. Adapt only the Java input in this
// checkout's build directory, never the package shared by other Flutter apps.
val justAudio = project(":just_audio")
justAudio.pluginManager.withPlugin("com.android.library") {
    val generated = justAudio.layout.buildDirectory.dir("generated/pipo/java")
    val pubspec = justAudio.file("../pubspec.yaml")
    val prepareSources = justAudio.tasks.register<Sync>("preparePipoAudioSources") {
        inputs.file(pubspec)
        from(justAudio.file("src/main/java"))
        into(generated)
        doLast {
            check(pubspec.readLines().any { it.trim() == "version: 0.10.6" }) {
                "Review Pipo's Android source hooks before changing just_audio 0.10.6"
            }
            val playerFile = destinationDir.resolve("com/ryanheise/just_audio/AudioPlayer.java")
            fun String.patchOnce(anchor: String, replacement: String): String {
                check(indexOf(anchor) >= 0 && indexOf(anchor) == lastIndexOf(anchor)) {
                    "Unexpected just_audio AudioPlayer.java hook: $anchor"
                }
                return replace(anchor, replacement)
            }
            val method = "public void onMethodCall(final MethodCall call, final Result result) {"
            val addSource = "mediaSources.add(getAudioSource(audioSources.get(i)));"
            val observer = "public class ObserverRenderer extends NoSampleRenderer {"
            val patched = playerFile.readText()
                // just_audio's clock observer consumes no samples. Its inherited EOS
                // makes Media3 seek back to the current position whenever a splice
                // shortens the playing period, even with the decoder far from the
                // cut. Keep the clock callbacks and let real streams set the high
                // water mark. No cached clock position can leak across a seek.
                .patchOnce(observer, """
                    $observer
                            @Override
                            public long getReadingPositionUs() {
                                return useLazyPreparation ? super.getReadingPositionUs() : 0L;
                            }
                """.trimIndent())
                .patchOnce(method, """
                    $method
                            if ("pipoSetEnd".equals(call.method) || "pipoCanSetEnd".equals(call.method)) {
                                if (useLazyPreparation || player == null) result.success(false);
                                else PipoClippingMediaSource.setEnd(player, mediaSources, call, result);
                                return;
                            }
                """.trimIndent())
                .patchOnce(addSource, """
                    Object entry = audioSources.get(i);
                                MediaSource source = getAudioSource(entry);
                                mediaSources.add(useLazyPreparation ? source :
                                    PipoClippingMediaSource.wrap(this.mediaSources, (Map<?, ?>) entry, source));
                """.trimIndent())
            playerFile.writeText(patched)
        }
    }
    justAudio.extensions.configure<com.android.build.api.dsl.LibraryExtension> {
        sourceSets.getByName("main").java.setSrcDirs(
            listOf(generated, rootProject.file("just_audio_patch"))
        )
    }
    justAudio.tasks.matching { it.name == "preBuild" }.configureEach {
        dependsOn(prepareSources)
    }
}
