import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.isFile) {
        localPropsFile.inputStream().use { load(it) }
    }
}

fun resolveConfig(propName: String, envName: String? = null, defaultValue: String = ""): String {
    val fromGradle = (project.findProperty(propName) as? String)?.trim()
    if (!fromGradle.isNullOrEmpty()) return fromGradle
    val fromLocal = localProps.getProperty(propName)?.trim()
    if (!fromLocal.isNullOrEmpty()) return fromLocal
    if (envName != null) {
        val fromLocalEnvKey = localProps.getProperty(envName)?.trim()
        if (!fromLocalEnvKey.isNullOrEmpty()) return fromLocalEnvKey
        val fromEnv = System.getenv(envName)?.trim()
        if (!fromEnv.isNullOrEmpty()) return fromEnv
    }
    return defaultValue
}

fun escapeBuildConfigString(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

val appVersionNameValue = resolveConfig("appVersionName", "QUESTCAST_APP_VERSION_NAME", "1.0.0")
val appVersionCodeValue = resolveConfig("appVersionCode", "QUESTCAST_APP_VERSION_CODE", "100")
    .toIntOrNull()?.coerceAtLeast(1) ?: 100
val updateManifestUrlValue = resolveConfig("updateManifestUrl", "QUESTCAST_UPDATE_MANIFEST_URL", "")
val buildCommitValue = resolveConfig("buildCommit", "QUESTCAST_BUILD_COMMIT", "local")
val feedbackUrlValue = resolveConfig("feedbackUrl", "QUESTCAST_FEEDBACK_URL", "")

val releaseStoreFilePath = resolveConfig("questcastStoreFile", "QUESTCAST_STORE_FILE", "")
val releaseStorePassword = resolveConfig("questcastStorePassword", "QUESTCAST_STORE_PASSWORD", "")
val releaseKeyAlias = resolveConfig("questcastKeyAlias", "QUESTCAST_KEY_ALIAS", "")
val releaseKeyPassword = resolveConfig("questcastKeyPassword", "QUESTCAST_KEY_PASSWORD", "")
val releaseKeystoreFile = releaseStoreFilePath.takeIf { it.isNotEmpty() }?.let { file(it) }
val hasReleaseKeystore = releaseKeystoreFile != null && releaseKeystoreFile.isFile

android {
    namespace = "com.questcast.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.questcast.app"
        minSdk = 29
        targetSdk = 34
        versionCode = appVersionCodeValue
        versionName = appVersionNameValue

        buildConfigField("String", "BUILD_COMMIT", "\"${escapeBuildConfigString(buildCommitValue)}\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"${escapeBuildConfigString(updateManifestUrlValue)}\"")
        buildConfigField("String", "APP_LICENSE", "\"MIT\"")
        buildConfigField("String", "FEEDBACK_URL", "\"${escapeBuildConfigString(feedbackUrlValue)}\"")
    }

    if (hasReleaseKeystore) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
