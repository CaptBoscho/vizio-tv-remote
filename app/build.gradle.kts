plugins {
    id("com.android.application") version "9.0.0"
}
android {
    namespace = "com.corbin.vizremote"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.corbin.vizremote"
        minSdk = 26
        targetSdk = 36
        versionCode = 10
        versionName = "1.9"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
