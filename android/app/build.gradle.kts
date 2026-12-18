import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use(::load)
}

val rustAbis = mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")

android {
    namespace = "dev.spielab.android"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "dev.spielab.android"
        minSdk = 29 // AudioPlaybackCapture and encoder header repetition
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += rustAbis.keys }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.getByName("main").jniLibs.directories.add(
        layout.buildDirectory.dir("rustJniLibs").get().asFile.path,
    )
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.material3:material3")
}

// The AirPlay sender is the shared Rust workspace (../core via android/native),
// cross-compiled with the NDK's clang. Cargo decides what needs rebuilding.
// local.properties may set rust.cargo (the cargo binary) and rust.path (a
// directory prepended to PATH, e.g. a rustup toolchain's bin).
val workspace = rootProject.file("..")
val cargoTasks = rustAbis.map { (abi, triple) ->
    tasks.register<Exec>("cargoBuild-$abi") {
        workingDir = workspace
        commandLine(
            localProperties.getProperty("rust.cargo") ?: "cargo",
            "build", "--release", "--locked", "-p", "spielab-android", "--target", triple,
        )
        doFirst {
            val host = if (System.getProperty("os.name").startsWith("Mac")) "darwin-x86_64" else "linux-x86_64"
            val bin = androidComponents.sdkComponents.ndkDirectory.get().asFile
                .resolve("toolchains/llvm/prebuilt/$host/bin")
            val clang = bin.resolve("${triple}29-clang").path
            val target = triple.replace('-', '_')
            environment("CARGO_TARGET_${target.uppercase()}_LINKER", clang)
            environment("CC_$target", clang)
            environment("AR_$target", bin.resolve("llvm-ar").path)
            localProperties.getProperty("rust.path")?.let {
                environment("PATH", "$it${File.pathSeparator}${System.getenv("PATH")}")
            }
        }
    }
}
val copyRustLibs = tasks.register<Copy>("copyRustLibs") {
    dependsOn(cargoTasks)
    rustAbis.forEach { (abi, triple) ->
        from(workspace.resolve("target/$triple/release/libspielab.so")) { into(abi) }
    }
    into(layout.buildDirectory.dir("rustJniLibs"))
}
tasks.named("preBuild") { dependsOn(copyRustLibs) }
