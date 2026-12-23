import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val hasGoogleServices = file("google-services.json").exists()
if (hasGoogleServices) {
    apply(plugin = "com.google.gms.google-services")
}

android {
    namespace = "com.backspace.mobile"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.backspace.mobile"
        minSdk = 26
        targetSdk = 35
        versionCode = 40
        versionName = "1.0.3"
        buildConfigField("String", "BASE_URL", "\"https://backspace-public.tail613fc0.ts.net:8443\"")
        buildConfigField("boolean", "FCM_CONFIGURED", hasGoogleServices.toString())
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

val rnnoiseRaw by configurations.creating

// rnnoise-kmp-android bundles native librnnoise_jni.so (minSdk 21), but its published AAR carries
// minCompileSdk=37 metadata and JDK-21 / Kotlin-2.4 bytecode in classes.jar. Repackage only the
// native libs + manifest with minCompileSdk=21 and an empty classes.jar, pairing it with our local
// JDK-17 / Kotlin-2.0 `cn.enaium.rnnoise.Jni` bridge.
val rnnoisePatchedAar = layout.buildDirectory.file("intermediates/rnnoise/rnnoise-kmp-android-native-only.aar")
val prepareRnnoiseAar by tasks.registering {
    inputs.files(rnnoiseRaw)
    outputs.file(rnnoisePatchedAar)
    doLast {
        val src = rnnoiseRaw.singleFile
        val dst = rnnoisePatchedAar.get().asFile
        dst.parentFile.mkdirs()
        val emptyJarBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { jarOut ->
                jarOut.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
                jarOut.write("Manifest-Version: 1.0\n".toByteArray(Charsets.UTF_8))
                jarOut.closeEntry()
            }
        }.toByteArray()
        ZipFile(src).use { zipIn ->
            ZipOutputStream(dst.outputStream().buffered()).use { zipOut ->
                val entries = zipIn.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val outEntry = ZipEntry(entry.name)
                    zipOut.putNextEntry(outEntry)
                    if (!entry.isDirectory) {
                        when (entry.name) {
                            "classes.jar" -> zipOut.write(emptyJarBytes)
                            "META-INF/com/android/build/gradle/aar-metadata.properties" -> {
                                val bytes = zipIn.getInputStream(entry).use { it.readBytes() }
                                val patched = String(bytes, Charsets.UTF_8)
                                    .replace(Regex("minCompileSdk=\\d+"), "minCompileSdk=21")
                                zipOut.write(patched.toByteArray(Charsets.UTF_8))
                            }
                            else -> zipIn.getInputStream(entry).use { it.copyTo(zipOut) }
                        }
                    }
                    zipOut.closeEntry()
                }
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.livekit:livekit-android:2.13.0")
    implementation("io.github.kaleyravideo:android-deepfilternet:0.0.8")
    rnnoiseRaw("cn.enaium.rnnoise:rnnoise-kmp-android:1.0.2-fixed.0.2.0@aar")
    implementation(files(rnnoisePatchedAar) { builtBy(prepareRnnoiseAar) })
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging-ktx")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
