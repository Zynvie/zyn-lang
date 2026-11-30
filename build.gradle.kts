import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    application
}

group = "dev.zyn"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    // Writes JVM bytecode for the compiler
    implementation("org.ow2.asm:asm:9.11.1")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Java 17 bytecode for both Kotlin and Java, whichever JDK (17 or newer) builds Zyn. The runtime in
// src/main/java goes into the jars Zyn builds, which run on Java 17 and newer.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
}

application {
    mainClass.set("zyn.MainKt")
    applicationName = "zyn"
}

tasks.test {
    useJUnitPlatform()
    // Tests run programs on threads with big stacks (deep recursion); keep the heap modest beside them
    maxHeapSize = "1g"
    // A UTF-8 locale, so Java passes non-ASCII command-line arguments to native test programs intact
    // (with a plain "C" locale it turns them into '?', as any Java program would)
    environment("LC_ALL", "C.UTF-8")
}
