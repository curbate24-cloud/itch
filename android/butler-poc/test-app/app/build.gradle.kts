import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val expectedButlerSha256 = "a8b404080ea2991c691b761297805d9e0c357ba0af9152b9e7f64f970ad39396"

android {
    namespace = "io.itch.unofficial.butlerpoc.testapp"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.itch.unofficial.butlerpoc.testapp"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-poc"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // Reuse the single source-of-truth harness without duplicating it.
    sourceSets {
        getByName("main") {
            kotlin.srcDir("../../harness")
        }
    }

    // Required on AGP 8.x alongside android:extractNativeLibs="true" so
    // libbutler.so is extracted into applicationInfo.nativeLibraryDir
    // where ProcessBuilder can execute it inside the untrusted_app sandbox.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin {
        jvmToolchain(21)
    }
}

val verifyButlerBinary by tasks.registering {
    val binary = layout.projectDirectory.file("src/main/jniLibs/arm64-v8a/libbutler.so")
    inputs.file(binary).optional()

    doLast {
        val file = binary.asFile
        if (!file.isFile) {
            throw GradleException(
                "Missing inspected Butler executable at ${file.absolutePath}. " +
                    "Copy the verified libbutler.so (SHA-256 $expectedButlerSha256) there before building."
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != expectedButlerSha256) {
            throw GradleException(
                "libbutler.so SHA-256 mismatch!\n" +
                    "  expected: $expectedButlerSha256\n" +
                    "  actual:   $actual"
            )
        }
        logger.lifecycle("Verified libbutler.so SHA-256: $actual (${file.length()} bytes)")
    }
}

tasks.named("preBuild") {
    dependsOn(verifyButlerBinary)
}

dependencies {
    androidTestImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
