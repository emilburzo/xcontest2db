plugins {
    kotlin("jvm") version "2.5.0"
    application
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.emilburzo.xcontest2db"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
}

val kotlin_exposed_version = "1.6.2"
val ktor_version = "3.6.3"
dependencies {
    testImplementation(kotlin("test-junit"))
    implementation("io.ktor:ktor-client-cio:${ktor_version}")
    implementation("io.ktor:ktor-client-content-negotiation:${ktor_version}")
    implementation("io.ktor:ktor-serialization-jackson:${ktor_version}")
    implementation("org.jetbrains.exposed:exposed-core:${kotlin_exposed_version}")
    implementation("org.jetbrains.exposed:exposed-dao:${kotlin_exposed_version}")
    implementation("org.jetbrains.exposed:exposed-jdbc:${kotlin_exposed_version}")
    implementation("org.jetbrains.exposed:exposed-jodatime:${kotlin_exposed_version}")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("org.jsoup:jsoup:1.24.1")
    implementation("org.slf4j:slf4j-api:2.0.20")
    implementation("ch.qos.logback:logback-classic:1.6.10")
    implementation("ch.qos.logback:logback-core:1.6.10")
    implementation("net.postgis:postgis-jdbc:2025.1.1")
}

tasks.test {
    useJUnit()
    testLogging { events("passed", "skipped", "failed") }
    systemProperty("user.timezone", "Europe/Bucharest") // start times are stored in the local time
}

tasks {
    shadowJar {
        archiveBaseName.set("xcontest2db")
        duplicatesStrategy = DuplicatesStrategy.INCLUDE // or the service files are dropped before they're merged
        mergeServiceFiles()
        manifest {
            attributes(mapOf("Main-Class" to "com.emilburzo.main.MainKt"))
        }
    }
}

application {
    mainClass.set("com.emilburzo.main.MainKt")
}
