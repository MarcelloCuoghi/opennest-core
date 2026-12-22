plugins {
    id("opennest.kotlin-library")
}

dependencies {
    api(project(":core-api"))
    api(project(":core-safety"))
    api(project(":core-alarm"))
    api(libs.kotlinx.coroutines.core)

    testImplementation(project(":test-fixtures"))
    testImplementation(libs.kotlinx.coroutines.test)
}
