plugins {
    id("com.android.library")
    `maven-publish`
}

group = "com.anr.trace"
version = "0.44.0"

android {
    namespace = "com.anr.trace"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        minSdk = 26
        buildConfigField("String", "ANR_TRACE_VERSION", "\"${project.version}\"")
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            // 保持已有 SDK 的 ABI 范围，避免新增未经验证的 Native 变体。
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.11.0")
    // 显式声明原构建实际解析的版本，确保独立构建与发布的 POM 一致。
    implementation("com.google.code.gson:gson:2.15.0")
    testImplementation("junit:junit:4.13.2")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "block-anr-trace"
            // Android 插件在配置后期创建 release 组件，从组件发布可保留传递依赖。
            afterEvaluate {
                from(components["release"])
            }
        }
    }
    repositories {
        maven {
            name = "local"
            url = rootProject.layout.buildDirectory.dir("repo").get().asFile.toURI()
        }
    }
}
