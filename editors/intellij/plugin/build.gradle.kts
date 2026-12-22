import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.zyn"
version = "0.4.0"

// Java 21 bytecode (what IntelliJ 2026.1 runs on), built by whichever JDK you have: 21 or newer
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
}

kotlin {
    // A new compiler (it reads newer IDEs' libraries), producing code that the Kotlin IntelliJ 2026.1 bundles can run
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
    }
}

// The IntelliJ plugin sets the Kotlin tasks' target to the platform's Java (25 for 2026.3): back to 21, like the
// Java tasks, so the plugin also runs in 2026.1
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget = JvmTarget.JVM_21
}

repositories {
    intellijPlatform {
        defaultRepositories()
    }
    mavenCentral()
}

dependencies {
    intellijPlatform {
        intellijIdea(providers.gradleProperty("platformVersion"))
        // For the optional debugging part (dev.zyn.intellij.debug.xml)
        bundledModule("intellij.platform.debugger")
        bundledModule("intellij.platform.debugger.impl")
        bundledModule("intellij.platform.dap")
        bundledModule("intellij.platform.dap.protocol")
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null } // keep working in newer versions
        }
    }
    // Searchable options need the whole IDE started headless: not worth it for one settings page
    buildSearchableOptions = false
    // Instrumentation adds checks for Java's @NotNull annotations; this plugin is Kotlin, which has its own
    instrumentCode = false
}

tasks.test {
    // The real zyn, for the test that talks to its language server (it's skipped if zyn isn't built)
    val zyn = rootDir.resolve("../../../compiler/build/zyn").canonicalFile
    if (zyn.exists()) systemProperty("zyn.command", zyn.path)
}
