buildscript {
    dependencies {
        // 固定内置 Kotlin 使用的编译工具版本，避免脱离宿主后回退到 AGP 的默认版本。
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}

plugins {
    id("com.android.application") version "9.5.1" apply false
    id("com.android.library") version "9.5.1" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
