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
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("zyn.MainKt")
    applicationName = "zyn"
}

tasks.test {
    useJUnitPlatform()
}
