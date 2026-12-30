plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    // Shared Lucent views and notification artwork use the same resource namespace, not the same UID.
    namespace = "space.linuxct.nothing.icongen"
    compileSdk = 36

    defaultConfig {
        applicationId = "space.linuxct.nothing.icongen.installer"
        minSdk = 34 // NsdManager.ServiceInfoCallback and specialUse foreground services
        targetSdk = 36
        versionCode = System.getenv("CI_VERSION_CODE")?.toIntOrNull() ?: 19
        versionName = System.getenv("CI_VERSION_NAME") ?: "1.0.0.$versionCode"
        ndk.abiFilters += "arm64-v8a"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { aidl = true }
    testOptions.unitTests.isIncludeAndroidResources = true
    sourceSets["main"].apply {
        java.srcDir("../shared/src/main/java")
        aidl.srcDir("../shared/src/main/aidl")
        res.srcDir("../app/src/main/res")
    }
    androidResources { noCompress += "apk" }
    packaging.resources.excludes += setOf("META-INF/versions/9/OSGI-INF/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

/** Release packaging takes the already signed CI artifact, never :app's unsigned release output. */
abstract class BundleIconGen : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val signedApk: RegularFileProperty

    @get:OutputDirectory
    abstract val assetsDirectory: DirectoryProperty

    @TaskAction fun bundle() {
        val directory = assetsDirectory.get().asFile
        directory.mkdirs()
        signedApk.get().asFile.copyTo(directory.resolve("IconGen.apk"), overwrite = true)
    }
}

androidComponents.onVariants { variant ->
    val source = providers.environmentVariable("ICONGEN_APK")
    val bundle = tasks.register<BundleIconGen>("bundle${variant.name.replaceFirstChar { it.uppercase() }}IconGen") {
        if (variant.buildType == "debug" && !source.isPresent) {
            dependsOn(":app:packageDebug")
            signedApk.set(project(":app").layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
        } else {
            signedApk.set(layout.file(source.map { rootProject.file(it) }))
        }
    }
    variant.sources.assets!!.addGeneratedSourceDirectory(bundle, BundleIconGen::assetsDirectory)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    implementation(files("../app/libs/apksig-8.11.0.jar"))
    implementation(files("../app/libs/bcpkix-jdk18on-1.80.2.jar"))
    implementation(files("../app/libs/bcprov-jdk18on-1.80.2.jar"))
    implementation(files("../app/libs/bcutil-jdk18on-1.80.2.jar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1") {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    implementation("org.conscrypt:conscrypt-android:2.8.0")
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}
