plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}
dependencies { testImplementation(libs.junit) }

// The image suite needs a host FatFs library, exfatprogs and the fixture-only Python environment.
tasks.test { exclude("**/ExFatImageTest*") }
tasks.register<Test>("exFatImages") {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    include("**/ExFatImageTest.class")
    systemProperty("java.library.path", rootProject.file("drivers/fat/build").absolutePath)
    jvmArgs("-Xcheck:jni")
    outputs.upToDateWhen { false }
}
