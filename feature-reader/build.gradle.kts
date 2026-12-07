import dev.shinsou.build.HostPlatform

// R5-1 (docs/architecture/0006 §4.2): reader (EPUB and image renderers, the EPUB browser view),
// local (imported files) and tts. Depends on the data, domain and core modules.
plugins {
    id("shinsou.kmp-library")
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    explicitApi()
    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(project(":core-network"))
            implementation(project(":domain"))
            implementation(project(":data-content"))
            implementation(project(":data-repository"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.ui)
            implementation(libs.coil)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.okio)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        val desktopMain by getting {
            dependencies {
                // The EPUB browser view embeds JavaFX's WebView (see the app's desktopMain).
                val javafx = libs.versions.javafx.get()
                listOf("base", "graphics", "controls", "web", "swing").forEach { module ->
                    implementation("org.openjfx:javafx-$module:$javafx:${HostPlatform.javafx}")
                }
            }
        }
        val desktopTest by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.sqldelight.sqlite.driver)
            }
        }
    }
}

// docs/architecture/0010 stage R8: the scale tests run in a heap of their own size, e.g. SHINSOU_PERF_HEAP=256m
// (a phone's heap) or 520m (the 400 MB archive of the baseline book and what an import adds to it); unset, the default.
tasks.withType<Test>().configureEach {
    providers.environmentVariable("SHINSOU_PERF_HEAP").orNull?.let { maxHeapSize = it }
    // docs/architecture/0012: the extreme-EPUB stress tests are chosen by the environment, so a change of it must run them again.
    inputs.property("shinsouStressEnvironment", providers.environmentVariablesPrefixedBy("SHINSOU_STRESS_").map { it.toSortedMap().toString() }.orElse(""))
    // The real-book batch test (RealBookBatchImportTest) is chosen by its environment too.
    inputs.property("shinsouRealBooksEnvironment", providers.environmentVariablesPrefixedBy("SHINSOU_REAL_BOOKS_").map { it.toSortedMap().toString() }.orElse(""))
    inputs.property("shinsouPerfExtreme", providers.environmentVariable("SHINSOU_PERF_EXTREME").orElse(""))
}
