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
    // Resolves projects' Maven dependencies (build.zyn), the way Maven itself does
    implementation("org.apache.maven.resolver:maven-resolver-supplier-mvn3:2.0.25")
    // The resolver logs through SLF4J: this keeps it quiet
    implementation("org.slf4j:slf4j-nop:2.0.17")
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

// The compiler written in Zyn (compiler/src) goes inside the jar, with a list of its files: `zyn build --native`
// builds it the first time and uses it to make C (see SelfHosted.kt)
val selfHostList = tasks.register("selfHostList") {
    val src = layout.projectDirectory.dir("compiler/src")
    val out = layout.buildDirectory.dir("generated/selfhost")
    inputs.dir(src)
    outputs.dir(out)
    doLast {
        val root = src.asFile
        val names = root.walkTopDown().filter { it.isFile && it.extension == "zyn" }
            .map { it.relativeTo(root).invariantSeparatorsPath }.sorted().toList()
        val list = out.get().file("selfhost/files.txt").asFile
        list.parentFile.mkdirs()
        list.writeText(names.joinToString("\n") + "\n")
    }
}

tasks.processResources {
    // The built-ins' signatures, the prelude, their docs and Zyn's version, which zyn-compiler embeds too
    from("lib") {
        into("lib")
    }
    // The C runtime that native programs are built with
    from("runtime") {
        into("native")
    }
    from("compiler/src") {
        include("**/*.zyn")
        into("selfhost/src")
    }
    from(selfHostList)
}

tasks.test {
    useJUnitPlatform()
    // Tests run programs on threads with big stacks (deep recursion); keep the heap modest beside them
    maxHeapSize = "1g"
    // A UTF-8 locale, so Java passes non-ASCII command-line arguments to native test programs intact
    // (with a plain "C" locale it turns them into '?', as any Java program would)
    environment("LC_ALL", "C.UTF-8")
    // SelfHostTest compares the compiler written in Zyn with this one, on these files too
    inputs.dir("compiler/src")
    inputs.file("compiler/build.zyn")
    inputs.dir("docs")
    // CasesTest runs the programs in tests/
    inputs.dir("tests")
}

// The documentation site (docs/ → build/docs). Its generator is in src/docs: it runs every example in the
// docs with Zyn while building, so `./gradlew docs` fails if an example is wrong or a link is broken.
val docsSourceSet = sourceSets.create("docs") {
    compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    runtimeClasspath += output + compileClasspath
}

sourceSets.test {
    compileClasspath += docsSourceSet.output
    runtimeClasspath += docsSourceSet.output
}

tasks.register<JavaExec>("docs") {
    group = "documentation"
    description = "Builds the documentation site into build/docs, running every example in it."
    classpath = docsSourceSet.runtimeClasspath
    mainClass.set("zyndocs.SiteKt")
    val out = layout.buildDirectory.dir("docs")
    args(file("docs").path, out.get().asFile.path)
    inputs.dir("docs")
    outputs.dir(out)
    maxHeapSize = "1g"
    environment("LC_ALL", "C.UTF-8")
}
