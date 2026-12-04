import java.util.Locale
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

// The fastlane changelogs are the single source of truth: the store listings, the
// GitHub release body and the in-app "what's new" dialog all read the same files.
// They are copied into assets/changelogs/<versionCode>.txt at build time.
abstract class CopyFastlaneChangelogsTask : DefaultTask() {
    @get:InputDirectory
    abstract val changelogs: DirectoryProperty

    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    @TaskAction
    fun copyChangelogs() {
        val target = assetsDir.get().dir("changelogs").asFile
        target.deleteRecursively()
        target.mkdirs()
        changelogs.get().asFile.listFiles()
            ?.filter { it.extension == "txt" }
            ?.forEach { it.copyTo(target.resolve(it.name), overwrite = true) }
    }
}

val copyFastlaneChangelogs = tasks.register<CopyFastlaneChangelogsTask>("copyFastlaneChangelogs") {
    changelogs.set(rootProject.layout.projectDirectory.dir("fastlane/metadata/android/en-US/changelogs"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            copyFastlaneChangelogs,
            CopyFastlaneChangelogsTask::assetsDir
        )
    }
}

// Release signing. The key and its password stay outside this public repo: local.properties
// (not in git) names a keystore.properties file with storeFile, storePassword, keyAlias and
// keyPassword. Without it, release builds come out unsigned.
val releaseSigning: Properties? = run {
    val local = Properties()
    rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use { local.load(it) }
    val path = local.getProperty("mbsi.signing") ?: System.getenv("MBSI_SIGNING")
    path?.let { file(it) }?.takeIf { it.exists() }?.let { f -> Properties().apply { f.reader().use { load(it) } } }
}

android {
    namespace = "neth.iecal.curbox"
    compileSdk = 35
    flavorDimensions += "version"

    lint {
        disable.add("NullSafeMutableLiveData")
        abortOnError = false
    }

    // Libraries ship strings for about 80 languages. Keep only the ones Curbox translates.
    androidResources {
        localeFilters += listOf("en", "ar", "de", "es", "it", "ja", "pt-rBR", "ru", "tr", "uz", "vi", "zh-rCN")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/**/LICENSE.txt",
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "META-INF/com/android/build/gradle/app-metadata.properties",
                "kotlin/**",
                "kotlin-tooling-metadata.json",
                "DebugProbesKt.bin"
            )
        }
    }

    defaultConfig {
        applicationId = "neth.iecal.curbox"
        minSdk = 26
        targetSdk = 36
        versionCode = 12
        versionName = "12"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resValue("string", "app_name", "MBSI nazoratchi")

        // The server phones use. Moving server: build with -PmbsiServer=https://new-address
        // (tests: -PmbsiServer=http://10.0.2.2:8897 reaches this computer from the emulator).
        val mbsiServer = (project.findProperty("mbsiServer") as String?)?.trim()?.trimEnd('/')
            ?: "https://mbsi-server.onrender.com"
        require(Regex("""https://[A-Za-z0-9.-]+(:[0-9]{1,5})?|http://(10\.0\.2\.2|127\.0\.0\.1|localhost):[0-9]{1,5}""").matches(mbsiServer)) {
            "mbsiServer must be an https:// address"
        }
        buildConfigField("String", "DEFAULT_SERVER_URL", "\"$mbsiServer\"")

        // Every flavor ships every feature unless it opts out below.
        buildConfigField("Boolean", "SUPPORTS_UI_HIDER", "true")
        buildConfigField("Boolean", "SUPPORTS_ANTI_UNINSTALL", "true")
        // Holds WRITE_SECURE_SETTINGS (granted once via Shizuku) so grayscale can
        // flip secure settings directly instead of shelling out per toggle.
        buildConfigField("Boolean", "SUPPORTS_WRITE_SECURE_SETTINGS", "true")
        // Links the phone to Curbox Admin (tools/pc-admin) over local WiFi.
        // Needs the INTERNET permission, so only flavors that declare it opt in.
        buildConfigField("Boolean", "SUPPORTS_ADMIN_LINK", "false")
    }

    productFlavors {
        // Fully offline.
        create("fdroid") {
            dimension = "version"
            versionNameSuffix = "-fdroid"
            buildConfigField("Boolean", "FDROID_VARIANT", "true")
        }

        // Offline except for the local WiFi link to Curbox Admin,
        // see src/full/AndroidManifest.xml.
        create("full") {
            dimension = "version"
            versionNameSuffix = "-full"
            buildConfigField("Boolean", "FDROID_VARIANT", "true")
            buildConfigField("Boolean", "SUPPORTS_ADMIN_LINK", "true")
        }

        // Play Store policy build: offline, strips the UI hider and anti
        // uninstall (no device admin), see src/playstore/AndroidManifest.xml.
        create("playstore") {
            dimension = "version"
            versionNameSuffix = "-playstore"
            buildConfigField("Boolean", "FDROID_VARIANT", "true")
            buildConfigField("Boolean", "SUPPORTS_UI_HIDER", "false")
            buildConfigField("Boolean", "SUPPORTS_ANTI_UNINSTALL", "false")
            buildConfigField("Boolean", "SUPPORTS_WRITE_SECURE_SETTINGS", "false")
        }
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("mbsiRelease") {
                storeFile = file(releaseSigning.getProperty("storeFile"))
                storePassword = releaseSigning.getProperty("storePassword")
                keyAlias = releaseSigning.getProperty("keyAlias")
                keyPassword = releaseSigning.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("mbsiRelease")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )

            // required because of hardcoded f-droid values
            applicationVariants.all {
                val variant = this
                if (variant.flavorName == "fdroid") {
                    variant.outputs
                        .map { it as com.android.build.gradle.internal.api.BaseVariantOutputImpl }
                        .forEach { output ->
                            val outputFileName = "app-fdroid-universal-release-unsigned.apk"
                            println("OutputFileName: $outputFileName")
                            output.outputFileName = outputFileName
                        }
                }
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"

            resValue("string", "app_name", "MBSI nazoratchi")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true
    }
}



dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)


    // QR Scanner & Generator
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    
    // Shizuku dependecies
    implementation (libs.api)
    implementation (libs.provider)

    implementation(libs.gson)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)

    implementation(libs.mpandroidchart)

}
androidComponents {
    onVariants { variant ->
        val variantName = variant.name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
        tasks.register("installAndGrantAccessibility$variantName") {
            group = "install"
            description = "Installs the app, grants Accessibility permission, and launches it"
            dependsOn("install$variantName")
            
            doLast {
                val adbPath = sdkComponents.adb.get().asFile.absolutePath
                val appId = variant.applicationId.get()
                Thread.sleep(2000)
                // Grant Accessibility Permission
                exec {
                    val baseId = "neth.iecal.curbox"
                    val services = "$appId/$baseId.services.AppBlockerService"

                    commandLine(adbPath, "shell", "settings", "put", "secure", "enabled_accessibility_services", services)
                }

                // Launch MainActivity
                exec {
                    val baseId = "neth.iecal.curbox"
                    commandLine(adbPath, "shell", "am", "start", "-n", "$appId/$baseId.ui.activity.FragmentActivity")
                }
            }
        }
    }
}

// Windows build fix. The AIDL compiler writes its full command line — including the
// user's home path — into a comment at the top of every generated .java file. When
// that path contains "\u" (e.g. C:\Users\user\...), javac reads it as an illegal
// unicode escape and the build fails. After AIDL runs and before javac compiles,
// turn the backslashes in that header comment into forward slashes.
tasks.withType<JavaCompile>().configureEach {
    doFirst {
        val aidlOut = layout.buildDirectory.dir("generated/aidl_source_output_dir").orNull?.asFile
        if (aidlOut != null && aidlOut.exists()) {
            aidlOut.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { f ->
                val lines = f.readText().split("\n").toMutableList()
                var changed = false
                for (i in 0 until minOf(6, lines.size)) {
                    if (lines[i].contains('\\')) {
                        lines[i] = lines[i].replace('\\', '/')
                        changed = true
                    }
                }
                if (changed) f.writeText(lines.joinToString("\n"))
            }
        }
    }
}
