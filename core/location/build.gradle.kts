plugins { alias(libs.plugins.android.library); alias(libs.plugins.ksp); alias(libs.plugins.hilt) }
android {
    namespace = "com.example.architecture.location"
    compileSdk = 37
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    implementation(project(":domain")); implementation(project(":core:foundation"))
    implementation(libs.location); implementation(libs.androidx.core); implementation(libs.coroutines.core); implementation(libs.hilt.android); ksp(libs.hilt.compiler)
}
