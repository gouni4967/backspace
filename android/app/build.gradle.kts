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
        versionCode = 35
        versionName = "0.1.34"
        buildConfigField("String", "BASE_URL", "\"https://backspace-public.tail613fc0.ts.net:8443\"")
        buildConfigField("boolean", "FCM_CONFIGURED", hasGoogleServices.toString())
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            val optimize = providers.gradleProperty("auditR8").orNull == "true"
            isMinifyEnabled = optimize
            if (optimize) proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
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

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.livekit:livekit-android:2.13.0")
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging-ktx")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
