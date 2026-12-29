// AGP 9.5.1 ембедить KGP 2.2.10; явний classpath піднімає Kotlin до версії з каталогу.
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
}
