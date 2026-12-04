plugins { alias(libs.plugins.kotlin.jvm) }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies { implementation(project(":core:foundation")); implementation(project(":domain")); implementation(libs.coroutines.core); testImplementation(libs.junit); testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2") }
