plugins { alias(libs.plugins.kotlin.jvm) }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { implementation(project(":core:foundation")); implementation(libs.coroutines.core); implementation("com.squareup.okhttp3:okhttp:4.12.0"); testImplementation(libs.junit); testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0"); testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0"); testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2") }
