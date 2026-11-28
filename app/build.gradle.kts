import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ------------------------------------------------------------------ versions --
// One source of pins: version.properties in the project root. local.properties is
// machine-local (sdk.dir) and must not carry versions, and hardcoded defaults in
// this file would drift silently - a missing file is a build error, not a fallback.
val versionPropsFile = rootProject.file("version.properties")
if (!versionPropsFile.exists()) {
    throw GradleException(
        "version.properties is missing from the project root ($versionPropsFile). " +
            "It is the only source of versionCode/versionName and the dsh/node pins; " +
            "restore it from git before building."
    )
}
val versionProps = Properties().apply {
    // Explicit UTF-8: Properties.load(InputStream) is ISO-8859-1, which would mangle
    // the Russian comments (and any non-ASCII value added later) silently.
    versionPropsFile.reader(Charsets.UTF_8).use { load(it) }
}
fun pinned(name: String): String = versionProps.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
    ?: throw GradleException("version.properties has no '$name' (expected in $versionPropsFile)")

val appVersionCode = pinned("versionCode").toInt()
val appVersionName = pinned("versionName")
val dshPinnedVersion = pinned("dshVersion")
val nodePinnedVersion = pinned("nodeVersion")

// ------------------------------------------------------------------- signing --
// A real release key comes from the environment and lives outside the repository:
//
//   DSH_KEYSTORE          path to the .jks/.keystore file
//   DSH_KEY_ALIAS         key alias inside it
//   DSH_KEYSTORE_PASSWORD store password
//   DSH_KEY_PASSWORD      key password
//
// `assembleRelease` without them fails here with this message. What must never
// happen is a release APK signed with the debug key or shipped unsigned: both
// install "over" the root-enabled app and hand the update to whoever holds
// ~/.android/debug.keystore.
val signingEnv = listOf("DSH_KEYSTORE", "DSH_KEY_ALIAS", "DSH_KEYSTORE_PASSWORD", "DSH_KEY_PASSWORD")
val missingSigningEnv = signingEnv.filter { System.getenv(it).isNullOrBlank() }
val wantsRelease = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
if (wantsRelease && missingSigningEnv.isNotEmpty()) {
    throw GradleException(
        "release signing is not configured: " + missingSigningEnv.joinToString(", ") +
            " " + (if (missingSigningEnv.size == 1) "is" else "are") + " not set. " +
            "Release builds require a keystore outside the repository " +
            "(generate one with keytool, see docs/BUILD.md); the debug key is never used for release."
    )
}
if (wantsRelease && !file(System.getenv("DSH_KEYSTORE")).exists()) {
    throw GradleException(
        "DSH_KEYSTORE points at ${System.getenv("DSH_KEYSTORE")}, which does not exist. " +
            "See docs/BUILD.md for how to generate and where to keep the release keystore."
    )
}

android {
    namespace = "dev.mshq.harness"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.mshq.harness"
        minSdk = 26
        // targetSdk 34: HarnessService uses the "specialUse" foreground-service type.
        // Android 14+ applies FGS types (and the matching FOREGROUND_SERVICE_SPECIAL_USE
        // permission) to apps targeting 34 or higher; the manifest mirrors this value.
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        // The whole runtime (Debian arm64 + node + dsh + pnpm) ships inside the APK
        // as assets/bootstrap/*.bin. Nothing is downloaded at runtime, so there is no
        // bootstrap base URL any more — do not reintroduce one.
        // Pins live in version.properties (see the top of this file).
        buildConfigField("String", "DSH_VERSION", "\"$dshPinnedVersion\"")
        buildConfigField("String", "NODE_VERSION", "\"$nodePinnedVersion\"")
        // WebView DevTools stay off in every shipped build. A development build turns them
        // on for one CDP session: `$env:DSH_WEBVIEW_DEBUG=1; build.ps1`. The flag lands in
        // BuildConfig, so a normal build cannot be attached to afterwards.
        buildConfigField("boolean", "WEBVIEW_DEBUG", (System.getenv("DSH_WEBVIEW_DEBUG") == "1").toString())
    }

    // lintVital runs on the shipped variant (debug is not debuggable, see buildTypes),
    // and its Play-Store advisories do not apply to a sideloaded personal build.
    // Every other lint check stays on and can still fail the build.


    packaging {
        jniLibs {
            // proot ships as libproot.so purely to get an exec-allowed directory; the
            // binary has to exist on disk, so the libs must be extracted from the APK.
            useLegacyPackaging = true
        }
        // Licensing/metadata files from the Kotlin and androidx jars are irrelevant
        // at runtime and only add APK bytes.
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1")
    }

    buildFeatures {
        buildConfig = true
        // No view binding: every screen is built in Kotlin, there are no XML layouts.
        viewBinding = false
    }

    // Release signing: only from the environment (see the checks at the top of this
    // file). The debug variant keeps the standard debug key; release never falls back
    // to it, because a debug-signed "update" installs silently over this root-enabled
    // app for anyone who holds ~/.android/debug.keystore.
    signingConfigs {
        if (missingSigningEnv.isEmpty()) {
            create("release") {
                storeFile = file(System.getenv("DSH_KEYSTORE"))
                storePassword = System.getenv("DSH_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("DSH_KEY_ALIAS")
                keyPassword = System.getenv("DSH_KEY_PASSWORD")
                // v3 (Android 9+) is what the platform checks during key rotation;
                // all three schemes are cheap, so keep them on together.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // The debug variant is the one that ships (it is signed with the local
            // debug key and installs in place, so an update keeps the bootstrapped
            // rootfs). That used to also mean android:debuggable="true", which turns
            // WebView DevTools on by itself — anyone with a USB cable could attach
            // over `adb forward` and drive the chat. Not a feature: the variant keeps
            // its id, but it is not debuggable.
            isDebuggable = false
        }
        release {
            isMinifyEnabled = false
            // Present only when DSH_KEYSTORE and friends are set; the configuration
            // time check at the top of the file has already failed otherwise.
            if (missingSigningEnv.isEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.all {
            // Without this a crashed test JVM reports only "non-zero exit value 1" and
            // the actual stdout/stderr of the tests is lost.
            it.testLogging {
                events("failed", "skipped")
                showStandardStreams = true
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }

    androidResources {
        // The bootstrap payload is an already-compressed gzip tar:
        //   assets/bootstrap/rootfs.bin         (~145 MB, gzip; exact bytes/hash in manifest.json)
        //   assets/bootstrap/proot-aarch64.bin  (~135 KB, gzip)
        // Keep them stored as-is: re-deflating gains nothing and costs build time.
        //
        // The opaque .bin extension is deliberate. aapt2 special-cases assets whose
        // name ends in `.gz`: it gunzips them at packaging time and ships the result
        // as `.tar` (576 MB, stored, uncompressed) — which silently breaks the
        // gzip stream the app expects. `.bin` is not special-cased anywhere.
        noCompress += listOf("bin", "xz")
    }

    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets")
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("com.google.android.material:material:1.13.0")

    // The sandbox/scope/launcher tests are plain JVM tests (no Robolectric), so a
    // single junit dependency is enough for `./gradlew testDebugUnitTest`. Without
    // it the test compilation fails and the only way to run them is an external
    // kotlinc + junit stack, which is exactly what kept them out of CI.
    testImplementation("junit:junit:4.13.2")
}