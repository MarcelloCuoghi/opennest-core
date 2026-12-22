plugins {
    id("opennest.kotlin-library")
}

dependencies {
    api(project(":core-api"))
    testImplementation(project(":core-safety"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.compileTestKotlin {
    compilerOptions.optIn.add("org.opennest.core.api.ExperimentalGattApi")
}
