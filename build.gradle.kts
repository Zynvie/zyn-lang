plugins {
    kotlin("jvm") version "2.0.21"
    application
}

group = "dev.zyn"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    // Writes JVM bytecode for the compiler
    implementation("org.ow2.asm:asm:9.7.1")
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("zyn.MainKt")
    applicationName = "zyn"
}

tasks.test {
    useJUnitPlatform()
}
