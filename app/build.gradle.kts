import groovy.json.JsonSlurper
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val previewBuild = providers.gradleProperty("myreaderPreview").orNull == "true"
val demoAssets = rootProject.file("demo-pack/assets")

if (previewBuild) {
    val verifyDemoPack by tasks.registering {
        inputs.dir(demoAssets)
        doLast {
            val pack = demoAssets.resolve("myreader-demo")
            val manifest = JsonSlurper().parse(pack.resolve("manifest.json")) as Map<*, *>
            val rows = manifest["items"] as List<*>
            check(manifest["revision"] == 1 && rows.size == 5)
            val expected = setOf("mp4", "docx", "txt", "cbz", "pdf")
            val formats = rows.map { raw ->
                val entry = raw as Map<*, *>
                val name = entry["name"] as String
                check(Regex("[a-z0-9-]+[.][a-z0-9]+").matches(name))
                val file = pack.resolve(name)
                check(file.length() == (entry["bytes"] as Number).toLong())
                val actual = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                    .joinToString("") { "%02x".format(it) }
                check(actual == entry["sha256"]) { "Built-in demo sample checksum mismatch: $name" }
                file.extension
            }.toSet()
            check(formats == expected)
        }
    }
    tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyDemoPack) }
}

android {
    namespace = "com.myreader"
    compileSdk = 35
    if (previewBuild) {
        sourceSets.getByName("main").assets.srcDir(demoAssets)
    }
    if (providers.gradleProperty("liveDiscovery").orNull == "true") {
        sourceSets.getByName("test").java.srcDir("src/liveDiscovery/java")
    }
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = if (previewBuild) "com.myreader.preview" else "com.myreader"
        manifestPlaceholders["myreaderAppLabel"] = if (previewBuild) "MyReader 预览" else "@string/app_name"
        minSdk = 26
        targetSdk = 35
        versionCode = if (previewBuild) 202612173 else 202612170
        versionName = if (previewBuild) "5.5.4-preview.1" else "5.5.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (!previewBuild) {
            val localProps = Properties().apply {
                val f = rootProject.file("local.properties")
                if (f.isFile) FileInputStream(f).use { load(it) }
            }
            val ksPath = System.getenv("MYREADER_KEYSTORE_PATH")
                ?.takeIf { it.isNotBlank() }
                ?: localProps.getProperty("myreader.keystore.path")?.takeIf { it.isNotBlank() }
            val ksPassword = System.getenv("MYREADER_KEYSTORE_PASSWORD")
                ?.takeIf { it.isNotBlank() }
                ?: localProps.getProperty("myreader.keystore.password")?.takeIf { it.isNotBlank() }
            val keyAliasVal = System.getenv("MYREADER_KEY_ALIAS")
                ?.takeIf { it.isNotBlank() }
                ?: localProps.getProperty("myreader.key.alias")?.takeIf { it.isNotBlank() }
            val keyPasswordVal = System.getenv("MYREADER_KEY_PASSWORD")
                ?.takeIf { it.isNotBlank() }
                ?: localProps.getProperty("myreader.key.password")?.takeIf { it.isNotBlank() }
            val ksFile = ksPath?.let { rootProject.file(it) }?.takeIf { it.isFile }
            if (ksFile != null && ksPassword != null && keyAliasVal != null && keyPasswordVal != null) {
                create("release") {
                    storeFile = ksFile
                    storePassword = ksPassword
                    keyAlias = keyAliasVal
                    keyPassword = keyPasswordVal
                }
            } else {
                logger.lifecycle(
                    "MyReader Release signing: MYREADER_KEYSTORE_* or local.properties myreader.keystore.* not configured; falling back to debug signing."
                )
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.window.size)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.security.crypto)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)

    implementation(libs.okhttp)
    implementation(libs.zxing)
    implementation(libs.jsoup)
    implementation(libs.rhino)
    implementation(libs.coil.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    debugImplementation(libs.androidx.ui.tooling)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
