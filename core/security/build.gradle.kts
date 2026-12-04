plugins { alias(libs.plugins.android.library) }
android {
    namespace = "com.example.architecture.security"
    compileSdk = 37
    defaultConfig { minSdk = 26; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    implementation(project(":domain")); implementation(project(":core:foundation")); implementation(libs.coroutines.core)
    androidTestImplementation("androidx.test:runner:1.7.0"); androidTestImplementation("androidx.test.ext:junit:1.3.0"); androidTestImplementation(libs.junit)
}
