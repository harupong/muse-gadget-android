plugins { id("com.android.library") }

android.defaultConfig.consumerProguardFiles("consumer-rules.pro")

dependencies {
    api(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation(project(":wakeword"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
}
