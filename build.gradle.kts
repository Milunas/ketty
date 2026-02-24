plugins {
    kotlin("jvm") version "2.0.21"
}

group = "com.ketty"
version = "0.1.0-SNAPSHOT"

val coroutinesVersion = "1.9.0"

dependencies {
    // Actor model foundation
    implementation("com.actors:actors:0.1.0-SNAPSHOT")

    // Kotlin coroutines (also used directly for TCP accept loop)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:$coroutinesVersion")

    // Logging
    implementation("ch.qos.logback:logback-classic:1.5.8")
    implementation("org.slf4j:slf4j-api:2.0.16")

    // Test
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.2")
    testImplementation("org.assertj:assertj-core:3.26.3")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:$coroutinesVersion")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Xms256m", "-Xmx512m", "-XX:+UseZGC", "-XX:+ZGenerational")
}

kotlin {
    jvmToolchain(21)
}
