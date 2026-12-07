/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

group = "io.github.rwpp"

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("com.android.library")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("maven-publish")
}

// Client builds use the external kernel. JitPack publishes a library AAR, which cannot
// embed a local AAR dependency; retain the upstream dependency for that library workflow.
val externalBrowserKernel = providers.gradleProperty("externalBrowserKernel").map { it.toBooleanStrict() }.orElse(System.getenv("JITPACK") == null)

kotlin {
    androidTarget()
    jvm("desktop")
    compilerOptions {
        freeCompilerArgs.add("-Xjvm-default=all")
    }
    sourceSets {
        val commonMain by getting {
            dependencies {
                api(compose.preview)
                api(compose.runtime)
                api(compose.foundation)
                api(compose.material3)
                api(compose.components.resources)
                api(compose.ui)
                api(project(":rwpp-core-api"))
                api("org.jetbrains.compose.material:material-icons-core:1.7.3")
                val koinVersion = findProperty("koin.version") as String
                val koinAnnotationsVersion = findProperty("koin.annotations.version") as String
                api("io.insert-koin:koin-annotations:${koinAnnotationsVersion}")
                api("io.insert-koin:koin-compose:${koinVersion}")
                val markdownVersion = findProperty("markdown.version") as String
                api("net.peanuuutz.tomlkt:tomlkt:0.3.7")
                implementation("com.eclipsesource.minimal-json:minimal-json:0.9.5")
                api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
                implementation("com.mikepenz:multiplatform-markdown-renderer:$markdownVersion")
                implementation("com.mikepenz:multiplatform-markdown-renderer-m3:$markdownVersion")
                implementation("party.iroiro.luajava:luajava:4.0.2")
                implementation("party.iroiro.luajava:lua54:4.0.2")
                implementation("sh.calvin.reorderable:reorderable:2.4.3")
                api("io.coil-kt.coil3:coil-compose:3.2.0")
                api("io.coil-kt.coil3:coil-network-okhttp:3.2.0")
            }
        }


        val androidMain by getting {
            dependencies {
                api("androidx.activity:activity-compose:1.10.1")
                api("androidx.appcompat:appcompat:1.7.1")
                api("androidx.core:core-ktx:1.16.0")
                if (externalBrowserKernel.get()) {
                    implementation(files(rootProject.layout.buildDirectory.file("browser-kernels/android/gecko-thin.aar")).builtBy(rootProject.tasks.named("prepareGeckoKernel")))
                } else {
                    implementation("org.mozilla.geckoview:geckoview:157.0.20260924084938")
                }
            }
        }

        val desktopMain by getting {
            dependencies {
                compileOnly(fileTree(
                    "dir" to "$rootDir/lib",
                    "include" to "lwjgl.jar"
                ))
                implementation(compose.desktop.common)
                // 读取当前进程工作集 / RSS；与桌面应用已有 JNA 版本保持一致。
                implementation("net.java.dev.jna:jna:5.15.0")
                implementation("net.java.dev.jna:jna-platform:5.15.0")
                implementation("me.friwi:jcefmaven:146.0.10")
                // Native binaries are exported by prepareDesktopKernel, not included in the application.
                // 主题美术包背景音乐：桌面端 OGG 解码（仓库 lib/ 已有的纯 Java 库）
                implementation(fileTree(
                    "dir" to "$rootDir/lib",
                    "include" to listOf("jogg-0.0.7.jar", "jorbis-0.0.15.jar")
                ))
            }
        }

        val desktopTest by getting {
            dependencies {
                // 原生浏览器测试使用桌面入口的菜单窗口和 WINDOW 浮层兼容处理。
                implementation(project(":rwpp-desktop"))
                implementation(compose.desktop.currentOs)
                implementation(compose.desktop.uiTestJUnit4)
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:${findProperty("kotlin.coroutines.version")}")
                implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
            }
        }
        val androidInstrumentedTest by getting {
            dependencies {
                implementation("androidx.test.ext:junit:1.2.1")
                implementation("androidx.test:runner:1.6.2")
                implementation("androidx.test:core:1.6.1")
            }
        }
    }
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("maven") {
                group = "io.github.rwpp"
                artifactId = "core"
                version = rootProject.version.toString()

                from(components.getByName("kotlin"))
            }
        }
    }
}

android {
    buildFeatures { buildConfig = true }
    compileSdk = (findProperty("android.compileSdk") as String).toInt()
    compileSdkMinor = 1
    namespace = "io.github.rwpp.core"
    defaultConfig {
        buildConfigField("boolean", "EXTERNAL_BROWSER_KERNEL", externalBrowserKernel.get().toString())
        minSdk = (findProperty("android.minSdk") as String).toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets["main"].res.srcDirs("src/androidMain/res")
    sourceSets["main"].assets.srcDir("src/androidMain/assets")
    if (externalBrowserKernel.get()) sourceSets["main"].assets.srcDir(rootProject.layout.buildDirectory.dir("browser-kernel-resources/android").get().asFile)
    sourceSets["main"].resources.srcDirs("src/commonMain/resources")

    compileOptions {
        // Align with androidx.core:core-ktx 1.16+ and other deps compiled for JVM 21
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlin {
        jvmToolchain(21)
    }
}

kotlin.sourceSets.getByName("desktopMain").resources.srcDir(rootProject.layout.buildDirectory.dir("browser-kernel-resources/desktop").get().asFile)
abstract class AndroidComposeAssetFiles {
    @get:javax.inject.Inject
    abstract val fileSystem: FileSystemOperations
}

// Compose's Android asset task copies files without removing deleted resources from its output.
val composeAssetFiles = objects.newInstance<AndroidComposeAssetFiles>().fileSystem
tasks.matching { it.name.startsWith("copy") && it.name.endsWith("ComposeResourcesToAndroidAssets") }.configureEach {
    val destination = layout.buildDirectory.dir("generated/assets/$name")
    doFirst { composeAssetFiles.delete { delete(destination) } }
}
if (externalBrowserKernel.get()) tasks.matching { it.name.contains("Assets") }.configureEach { dependsOn(rootProject.tasks.named("prepareGeckoKernel")) }
tasks.matching { it.name == "desktopProcessResources" }.configureEach { dependsOn(rootProject.tasks.named("prepareDesktopKernel")) }
tasks.withType<Test>().matching { it.name == "desktopTest" }.configureEach {
    systemProperty("rwjs.test.kernelAssets", rootProject.layout.buildDirectory.dir("browser-kernels/desktop").get().asFile.absolutePath)
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED", "--add-opens=java.desktop/sun.awt=ALL-UNNAMED")
    if (System.getenv("RWJS_BROWSER_NATIVE_TEST") == "1") {
        forkEvery = 1; maxParallelForks = 1
        systemProperty("user.home", layout.buildDirectory.dir("tmp/browser-kernel-native-home").get().asFile.absolutePath)
    }
}
apply(from = rootProject.file("packaging/gecko-runtime.gradle.kts"))

// The diagnostic host can instrument itself under its already-approved package/signature.
// This flag is never used for client artifacts; only its debug variant contains the tests.
if (providers.gradleProperty("browserKernelIntegrationHost").orNull == "true") {
    kotlin.sourceSets.maybeCreate("androidDebug").apply {
        kotlin.srcDir("src/androidInstrumentedTest/kotlin")
        dependencies {
            implementation("androidx.test.ext:junit:1.2.1")
            implementation("androidx.test:runner:1.6.2")
            implementation("androidx.test:core:1.6.1")
        }
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-test-junit:" + findProperty("kotlin.version") as String)
    // AccountPresenceHeartbeatTest 用本地 MockWebServer 验证账号心跳循环
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    // ModPlaytimeControllerTest 验证真实累计请求以及持久队列不保存原 token。
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    val koinAnnotationsVersion = findProperty("koin.annotations.version") as String
    add("kspAndroid", "io.insert-koin:koin-ksp-compiler:$koinAnnotationsVersion")
    add("kspDesktop", "io.insert-koin:koin-ksp-compiler:$koinAnnotationsVersion")
}
