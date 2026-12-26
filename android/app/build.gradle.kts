import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
    alias(libs.plugins.serialization)
}

android {
    namespace = "io.github.vorpilo.glide"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.vorpilo.glide"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Good for your own phone. An app that is given to others needs a key of its own.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    testOptions.unitTests.all {
        it.jvmArgs("--enable-native-access=ALL-UNNAMED") // for Conscrypt, which is not pure Java
        // The build script is quiet and deletes the reports, so failures have to say everything here.
        it.testLogging.quiet {
            events("failed")
            exceptionFormat = TestExceptionFormat.FULL
            showStackTraces = false
        }
    }
}

/** Puts the licence files of the project into the app, so that both always say the same. */
abstract class CopyLicences : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val texts: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val folder: DirectoryProperty

    @get:Inject
    abstract val files: FileSystemOperations

    @TaskAction
    fun copy() {
        files.sync {
            from(texts)
            into(folder)
        }
    }
}

val copyLicences = tasks.register<CopyLicences>("copyLicences") {
    texts.from(rootDir.resolve("../LICENSE"), rootDir.resolve("../THIRD-PARTY-LICENSES.md"))
}

androidComponents {
    onVariants { it.sources.assets?.addGeneratedSourceDirectory(copyLicences, CopyLicences::folder) }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.compose)
    constraints {
        implementation(libs.guava) {
            because("CameraX asks for an older one with CVE-2026-102554")
        }
    }
    implementation(libs.zxing)
    implementation(libs.bouncycastle)
    implementation(libs.serialization)
    implementation(libs.coroutines)
    testImplementation(libs.conscrypt) // Android brings it along, a PC does not
    testImplementation(libs.junit)
}
