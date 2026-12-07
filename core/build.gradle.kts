import dev.shinsou.build.HostPlatform

// R5-1 (docs/architecture/0006 §4.2): concurrent, crypto, files, logging and the generated
// buildinfo. Depends on no other module of the app.
plugins {
    id("shinsou.kmp-library")
    id("shinsou.codegen")
    alias(libs.plugins.kotlinSerialization)
}

shinsouCodegen {
    buildInfo()
}

kotlin {
    explicitApi()
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.okio)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.libsodium.bindings)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        val androidMain by getting {
            dependencies {
                // 與 ionspin 綁定同版本的 JNA（aar）；PlatformPwhash.jvm.kt 直接以位元組呼叫 libsodium。
                implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
            }
        }
        val desktopMain by getting {
            dependencies {
                implementation(libs.jna)
            }
        }
        val desktopTest by getting {
            dependencies {
                // The host's Skia runtime (what compose.desktop.currentOs brings the app).
                implementation("org.jetbrains.compose.desktop:desktop-jvm-${HostPlatform.composeDesktop}:${libs.versions.compose.get()}")
            }
        }
    }
}
