plugins {
    id("opennest.kotlin-library")
}

dependencies {
    api(project(":core-api"))
    api(project(":core-safety"))
    api(project(":core-alarm"))
    api(libs.kotlinx.coroutines.core)
    // Solo il runtime: nessun plugin del compilatore, la mappatura è esplicita (PersistedStateCodec).
    implementation(libs.kotlinx.serialization.json)

    testImplementation(project(":test-fixtures"))
    testImplementation(libs.kotlinx.coroutines.test)
}
