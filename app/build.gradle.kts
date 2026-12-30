plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

android {
    namespace = "com.truecolor.probe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.truecolor.probe"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-probe"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("releaseApk") {
                groupId = "com.truecolor"
                artifactId = "truecolor-probe"
                version = System.getenv("PUBLISH_VERSION") ?: android.defaultConfig.versionName ?: "0.1.0-probe"

                artifact(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk")) {
                    builtBy(tasks.named("assembleDebug"))
                    extension = "apk"
                }

                pom {
                    name.set("TrueColor Probe APK")
                    description.set("Phase 0 Camera2 hardware capability probe APK for Nothing Phone (3a).")
                    url.set("https://github.com/ex0skeleton/camera-app")
                }
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/ex0skeleton/camera-app")
                credentials {
                    username = System.getenv("GITHUB_ACTOR") ?: ""
                    password = System.getenv("GITHUB_TOKEN") ?: ""
                }
            }
        }
    }
}

