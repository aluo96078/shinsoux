// R5-1 (docs/architecture/0006 §4.2): content (the SQL content store, blobs, acquisition),
// annotation and search. Depends on :data-persistence-api, :domain and :core.
plugins {
    id("shinsou.kmp-library")
    id("shinsou.sqldelight")
    alias(libs.plugins.kotlinSerialization)
}

// C4 (docs/architecture/0007 §6.2): one database per table group, query code only.
sqldelight {
    databases {
        create("ContentAnnotationDatabase") {
            packageName.set("dev.shinsou.kmp.annotation.sql")
        }
        // C3: a second table group of this module, so its .sq files are in a folder of their own.
        create("LegacyHotStateDatabase") {
            packageName.set("dev.shinsou.kmp.content.hotstate.sql")
            srcDirs("src/commonMain/sqldelight-hotstate")
        }
    }
}

kotlin {
    explicitApi()
    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(project(":domain"))
            implementation(project(":data-persistence-api"))
            api(libs.sqldelight.runtime)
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
                implementation(libs.sqldelight.sqlite.driver)
            }
        }
    }
}

// docs/architecture/0011: the large-blob tests run in a heap of their own size, e.g. SHINSOU_PERF_HEAP=64m (a phone's); unset, the default.
tasks.withType<Test>().configureEach {
    providers.environmentVariable("SHINSOU_PERF_HEAP").orNull?.let { maxHeapSize = it }
}
