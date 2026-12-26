import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val workspaceDir = rootDir
val cargoExe = System.getenv("CARGO") ?: "cargo"
val ndkVersionValue = "28.2.13676358"

val sdkDir: File = run {
    val localProps = File(workspaceDir, "local.properties")
    if (localProps.exists()) {
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        val dir = props.getProperty("sdk.dir")
        if (!dir.isNullOrBlank()) {
            return@run File(dir)
        }
    }
    val envDir = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
        ?: error("ANDROID_HOME or local.properties sdk.dir must be set")
    File(envDir)
}
val ndkDir = File(sdkDir, "ndk/$ndkVersionValue")

val hostTriple: String = run {
    val proc = ProcessBuilder("rustc", "-vV").redirectErrorStream(true).start()
    val text = proc.inputStream.bufferedReader().use { it.readText() }
    proc.waitFor()
    val line = text.lines().firstOrNull { it.startsWith("host: ") }
    line?.removePrefix("host: ")?.trim()?.takeIf { it.isNotEmpty() } ?: "x86_64-unknown-linux-gnu"
}
val hostLibName = when {
    hostTriple.contains("windows") -> "browser_bridge.dll"
    hostTriple.contains("apple") -> "libbrowser_bridge.dylib"
    else -> "libbrowser_bridge.so"
}
val hostTargetDir = layout.buildDirectory.dir("rust-host-target").get().asFile
val hostDebugDir = File(hostTargetDir, "$hostTriple/debug")

fun cargoEnv(): Map<String, String> = mapOf(
    "ANDROID_HOME" to sdkDir.absolutePath,
    "ANDROID_SDK_ROOT" to sdkDir.absolutePath,
    "ANDROID_NDK_HOME" to ndkDir.absolutePath,
    "CARGO_TARGET_DIR" to hostTargetDir.absolutePath,
)

val cargoBuildDebug = tasks.register<Exec>("cargoBuildRustDebug") {
    workingDir = workspaceDir
    environment(cargoEnv())
    inputs.files(fileTree(workspaceDir.resolve("rust")))
    outputs.file(File(hostDebugDir, hostLibName))
    commandLine(cargoExe, "build", "--locked", "--target", hostTriple, "-p", "android-bridge")
}

val generateUniFFiKotlin = tasks.register<Exec>("generateUniFFiKotlin") {
    dependsOn(cargoBuildDebug)
    val outDir = layout.buildDirectory.dir("generated/uniffi")
    val libFile = File(hostDebugDir, hostLibName)
    inputs.file(libFile)
    inputs.file(File(workspaceDir, "rust/android-bridge/uniffi.toml"))
    outputs.dir(outDir)
    workingDir = workspaceDir
    environment(cargoEnv())
    commandLine(
        cargoExe, "run", "--locked", "--quiet",
        "--target", hostTriple,
        "-p", "uniffi-bindgen-runner", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", libFile.absolutePath,
        "--language", "kotlin",
        "--config", File(workspaceDir, "rust/android-bridge/uniffi.toml").absolutePath,
        "--out-dir", outDir.get().asFile.absolutePath,
    )
}

val syncNavigationFixtures = tasks.register<Copy>("syncNavigationFixtures") {
    from(File(workspaceDir, "fixtures/navigation.tsv"))
    into(layout.buildDirectory.dir("generated/assets"))
}

android {
    namespace = "dev.m0browser"
    compileSdk = 35
    ndkVersion = ndkVersionValue

    defaultConfig {
        applicationId = "dev.m0browser"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testBuildType = "release"
        testProguardFile("proguard-test-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    signingConfigs {
        getByName("debug") {
            // Override debug signing with the shared preview keystore when provided (e.g. CI)
            // so release APK and androidTest APK share the same certificate and updates work across runs.
            val previewFile = System.getenv("M0_KEYSTORE_FILE")
            if (!previewFile.isNullOrBlank() && File(previewFile).isFile) {
                storeFile = File(previewFile)
                storePassword = System.getenv("M0_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("M0_KEY_ALIAS")
                keyPassword = System.getenv("M0_KEY_PASSWORD")
            }
            // Otherwise debug keystore is generated automatically by AGP.
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            isDebuggable = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    sourceSets {
        getByName("main") {
            java.srcDir(layout.buildDirectory.dir("generated/uniffi"))
            assets.srcDir(layout.buildDirectory.dir("generated/assets"))
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

for (buildType in listOf("debug", "release")) {
    val capitalized = buildType.replaceFirstChar { it.uppercaseChar() }
    val jniOut = layout.buildDirectory.dir("generated/rust/$buildType/jniLibs")
    val cargoTask = tasks.register<Exec>("cargoNdk${capitalized}") {
        workingDir = workspaceDir
        environment(cargoEnv() + mapOf("CARGO_TARGET_DIR" to File(workspaceDir, "target").absolutePath))
        val profileArgs = if (buildType == "release") listOf("--release") else listOf()
        commandLine(
            cargoExe, "ndk",
            "-t", "arm64-v8a", "-t", "x86_64", "--platform", "29",
            "-o", jniOut.get().asFile.absolutePath,
            "build", "--locked", "-p", "android-bridge",
            *profileArgs.toTypedArray(),
        )
        inputs.files(fileTree(File(workspaceDir, "rust")))
        inputs.files(File(workspaceDir, "Cargo.lock"))
        outputs.dir(jniOut)
    }
    android.sourceSets.getByName(buildType).jniLibs.srcDir(jniOut)

    tasks.matching {
        it.name == "merge${capitalized}JniLibFolders" ||
            it.name == "merge${capitalized}NativeLibs" ||
            it.name == "compile${capitalized}Kotlin"
    }.configureEach {
        dependsOn(cargoTask, generateUniFFiKotlin, syncNavigationFixtures)
    }
}

tasks.configureEach {
    if (name.startsWith("pre") && name.endsWith("Build")) {
        dependsOn(generateUniFFiKotlin, syncNavigationFixtures)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.webkit:webkit:1.16.0")
    // UniFFI Kotlin bindings load browser_bridge via JNA. JNA 5.16+ supports 16 KB page sizes; use AAR on Android.
    implementation("net.java.dev.jna:jna:5.17.0@aar")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:orchestrator:1.5.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
