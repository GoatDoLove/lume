// O "jogo" dos testes de ponta a ponta. Não faz parte do produto.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "lume.probe"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "io.github.goatdolove.lume.probe"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1"
    }
    signingConfigs {
        getByName("debug") { storeFile = rootProject.file("debug.keystore") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
