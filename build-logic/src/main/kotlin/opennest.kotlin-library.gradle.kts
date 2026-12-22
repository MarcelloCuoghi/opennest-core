import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Modulo Kotlin/JVM puro: nessuna dipendenza Android (CLAUDE.md, regole di codice).
plugins {
    kotlin("jvm")
}

val libs = versionCatalogs.named("libs")

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    testImplementation(platform(libs.findLibrary("junit-bom").get()))
    testImplementation(libs.findLibrary("junit-jupiter").get())
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly(libs.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
