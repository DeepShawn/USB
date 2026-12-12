plugins {
    alias(libs.plugins.android.app)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

android {
    namespace = "io.github.deepshawn.usb"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "io.github.deepshawn.usb"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.icons)
    implementation(libs.datastore)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.compose)
    implementation(libs.coroutines)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.junit)
}

val copyNotices = tasks.register<Sync>("copyNotices") {
    from(rootProject.projectDir) { include("LICENSE", "THIRD_PARTY_NOTICES", "licenses/*.txt") }
    into(layout.buildDirectory.dir("notices"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("notices"))
tasks.named("preBuild") { dependsOn(copyNotices) }
