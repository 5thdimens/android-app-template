plugins { alias(libs.plugins.android.library); alias(libs.plugins.compose) }
android { namespace = "com.example.architecture.settings"; compileSdk = 37; defaultConfig { minSdk = 26 }; buildFeatures { compose = true }; compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 } }
dependencies { implementation(project(":domain")); implementation(project(":ui-kit")); implementation(platform(libs.compose.bom)); implementation(libs.compose.ui); implementation(libs.compose.material3) }
