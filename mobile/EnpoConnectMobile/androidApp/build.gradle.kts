import java.util.Properties
import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import com.google.gms.googleservices.GoogleServicesTask
import groovy.json.JsonSlurper

fun String.asBuildConfigString(): String = "\"${replace("\\", "\\\\").replace("\"", "\\\"")}\""

fun String.isBoundedFirebaseEmulatorHost(): Boolean = length in 1..253 &&
    !contains(Regex("[/:@\\s]")) &&
    split('.').all { label ->
        fun Char.isAsciiLetterOrDigit() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
        label.length in 1..63 && label.first().isAsciiLetterOrDigit() && label.last().isAsciiLetterOrDigit() &&
            label.all { it.isAsciiLetterOrDigit() || it == '-' }
    }

fun File.sha256(): String = MessageDigest.getInstance("SHA-256")
    .digest(readBytes())
    .joinToString("") { byte -> "%02x".format(byte) }

val enpoProductionPublicBaseUrl = "https://api.botglobalservice.com"
val enpoDebugPublicBaseUrl = providers.gradleProperty("enpoDebugPublicBaseUrl")
    .orElse(providers.environmentVariable("ENPO_DEBUG_PUBLIC_BASE_URL"))
    .getOrElse(enpoProductionPublicBaseUrl)
val enpoSparkInboxServerId = providers.gradleProperty("enpoSparkInboxServerId").getOrElse("")
check(enpoSparkInboxServerId.isEmpty() || enpoSparkInboxServerId.matches(Regex("[a-z0-9][a-z0-9-]{0,79}"))) {
    "ENPO Spark inbox requires a canonical TEST server ID."
}
val enpoFirebaseEmulatorEnabledText = providers.gradleProperty("enpoFirebaseEmulatorEnabled")
    .orElse(providers.environmentVariable("ENPO_FIREBASE_EMULATOR_ENABLED"))
    .getOrElse("false")
val enpoFirebaseEmulatorEnabled = enpoFirebaseEmulatorEnabledText.toBooleanStrictOrNull()
    ?: error("ENPO Firebase emulator enablement must be exactly true or false.")
val enpoFirebaseEmulatorHost = providers.gradleProperty("enpoFirebaseEmulatorHost")
    .orElse(providers.environmentVariable("ENPO_FIREBASE_EMULATOR_HOST"))
    .getOrElse("")

check(!enpoFirebaseEmulatorEnabled || enpoFirebaseEmulatorHost.isBoundedFirebaseEmulatorHost()) {
    "ENPO Firebase emulator requires a bounded host without a scheme, path, credentials or port."
}
check(enpoFirebaseEmulatorEnabled || enpoFirebaseEmulatorHost.isEmpty()) {
    "ENPO Firebase emulator host requires explicit emulator enablement."
}

val legacySigningFile = file(
    System.getProperty("user.home") + "/.android/enpo-connect/signing.properties",
)
val enpoSigningProperties = Properties().apply {
    if (legacySigningFile.exists()) {
        legacySigningFile.inputStream().use(::load)
    }
}
val enpoStoreFile = enpoSigningProperties.getProperty("storeFile")?.takeIf(String::isNotBlank)
val enpoStorePassword = enpoSigningProperties.getProperty("storePassword")?.takeIf(String::isNotBlank)
val enpoKeyAlias = enpoSigningProperties.getProperty("keyAlias")?.takeIf(String::isNotBlank)
val enpoKeyPassword = enpoSigningProperties.getProperty("keyPassword")?.takeIf(String::isNotBlank)
val enpoSigningValues = listOf(enpoStoreFile, enpoStorePassword, enpoKeyAlias, enpoKeyPassword)
val enpoSigningConfigured = enpoSigningValues.all { it != null }

check(enpoSigningValues.none { it != null } || enpoSigningConfigured) {
    "ENPO release signing is partially configured. Provide all values in the external signing file."
}

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.googleServices)
}

dependencies {
    implementation(projects.enpoConnectMobile.composeApp)
    implementation(projects.firebaseMessaging)
    implementation("com.google.firebase:firebase-auth:24.0.1")
    implementation("com.google.firebase:firebase-functions:22.1.1")
    implementation("com.google.firebase:firebase-appcheck-playintegrity:19.4.1")
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment)
    implementation(libs.compose.uiToolingPreview)
    implementation(libs.zxing.core.api23)
    implementation(libs.zxing.android.embedded) {
        isTransitive = false
    }
}

android {
    namespace = "com.enpo.connect"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    bundle {
        language {
            enableSplit = false
        }
    }

    defaultConfig {
        applicationId = "com.enpo.connect"
        minSdk = 24
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 5
        versionName = "1.0.3"
        manifestPlaceholders["usesCleartextTraffic"] = "false"
    }

    signingConfigs {
        if (enpoSigningConfigured) {
            create("legacyRelease") {
                storeFile = file(enpoStoreFile!!)
                storePassword = enpoStorePassword
                keyAlias = enpoKeyAlias
                keyPassword = enpoKeyPassword
            }
        }
    }

    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".test"
            buildConfigField("String", "SPARK_INBOX_SERVER_ID", enpoSparkInboxServerId.asBuildConfigString())
            buildConfigField("String", "FIREBASE_ENVIRONMENT", "test".asBuildConfigString())
            buildConfigField("boolean", "FIREBASE_EMULATOR_ENABLED", enpoFirebaseEmulatorEnabled.toString())
            buildConfigField("String", "FIREBASE_EMULATOR_HOST", enpoFirebaseEmulatorHost.asBuildConfigString())
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            buildConfigField("String", "PUBLIC_BASE_URL", enpoDebugPublicBaseUrl.asBuildConfigString())
            buildConfigField("String", "NETWORK_ENVIRONMENT", "development".asBuildConfigString())
        }
        getByName("release") {
            buildConfigField("String", "SPARK_INBOX_SERVER_ID", "".asBuildConfigString())
            buildConfigField("String", "FIREBASE_ENVIRONMENT", "production".asBuildConfigString())
            buildConfigField("boolean", "FIREBASE_EMULATOR_ENABLED", "false")
            buildConfigField("String", "FIREBASE_EMULATOR_HOST", "".asBuildConfigString())
            isMinifyEnabled = false
            manifestPlaceholders["usesCleartextTraffic"] = "false"
            buildConfigField("String", "PUBLIC_BASE_URL", enpoProductionPublicBaseUrl.asBuildConfigString())
            buildConfigField("String", "NETWORK_ENVIRONMENT", "production".asBuildConfigString())
            if (enpoSigningConfigured) {
                signingConfig = signingConfigs.getByName("legacyRelease")
            }
        }
    }

    buildFeatures.buildConfig = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_11)
}

tasks.register("verifyEnpoMigrationIdentity") {
    group = "verification"
    description = "Verifies the immutable ENPO package and API floor during migration."
    doLast {
        check(android.defaultConfig.applicationId == "com.enpo.connect")
        check(android.defaultConfig.minSdk == 24)
    }
}

val verifyEnpoFirebaseConfiguration = tasks.register("verifyEnpoFirebaseConfiguration") {
    group = "verification"
    description = "Verifies all separately provisioned ENPO Firebase variant configurations."
}

androidComponents.onVariants { variant ->
    val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
    val configurationPath = "src/${variant.buildType}/google-services.json"
    val configuration = layout.projectDirectory.file(configurationPath).asFile
    val expectedPackage = variant.applicationId.get()
    val verifyConfiguration = tasks.register("verifyEnpo${variantName}FirebaseConfiguration") {
        group = "verification"
        description = "Requires an explicit Firebase configuration for ENPO ${variant.name}."
        doLast {
            check(variant.buildType == "debug") {
                "Production Firebase project/app identity is not approved or provisioned; release is disabled."
            }
            check(configuration.isFile) {
                "Provision EnpoConnectMobile/androidApp/$configurationPath for $expectedPackage. " +
                    "Root and other variant Firebase configurations are not permitted as fallbacks."
            }
            // Parse structurally: whitespace and formatting must not affect package validation.
            val json = try {
                JsonSlurper().parse(configuration) as? Map<*, *>
            } catch (_: Exception) {
                // Parser exceptions may contain SDK configuration values; keep diagnostics minimal.
                error("The ENPO $variantName Firebase configuration is not valid JSON.")
            }
            val clients = json?.get("client") as? List<*>
            val project = json?.get("project_info") as? Map<*, *>
            check(project?.get("project_id") == "enpo-connect-ac95e" &&
                project["project_number"] == "1050239113874") {
                "ENPO Test requires the approved Firebase project identity."
            }
            check(clients?.size == 1 && ((clients.single() as? Map<*, *>)
                ?.get("client_info") as? Map<*, *>)?.get("mobilesdk_app_id") ==
                "1:1050239113874:android:9c956c25b2ee6368ee644b") {
                "ENPO Test requires exactly the approved Android Firebase app."
            }
            val packages = clients?.map { client ->
                val info = (client as? Map<*, *>)?.get("client_info") as? Map<*, *>
                val androidInfo = info?.get("android_client_info") as? Map<*, *>
                androidInfo?.get("package_name")
            }
            check(!packages.isNullOrEmpty() && packages.all { it == expectedPackage }) {
                "The ENPO $variantName Firebase configuration must contain only $expectedPackage clients."
            }
        }
    }
    verifyEnpoFirebaseConfiguration.configure { dependsOn(verifyConfiguration) }
    tasks.matching { it.name == "pre${variantName}Build" }.configureEach {
        dependsOn(verifyConfiguration)
    }
    tasks.withType<GoogleServicesTask>().configureEach {
        if (name == "process${variantName}GoogleServices") {
            // Pin the plugin input as well as validation, including direct process task invocation.
            googleServicesJsonFiles.set(listOf(configuration))
            googleServicesJsonFiles.disallowChanges()
            dependsOn(verifyConfiguration)
        }
    }
}

tasks.register("verifyEnpoProductBranding") {
    group = "verification"
    description = "Verifies the authoritative ENPO launcher and product artwork."
    doLast {
        val expectedAssets = mapOf(
            file("src/main/res/drawable/connect_launcher_mark.png") to
                "51a9586ee94592a95ea95405d97ea7c49d4e6f6b50af557e99151cc365516fb6",
            file("../composeApp/src/commonMain/composeResources/drawable/connect_logo_dark.png") to
                "8a8e3ac2f7cbc8302c926665d66c7e711f5202dcd9673c7ad61c353688ff7b45",
            file("../composeApp/src/commonMain/composeResources/drawable/connect_logo_light.png") to
                "05468c71bf0b04ad303c0359666155341e844084aa11ee44a19fd4ee439fe0d3",
            file("../composeApp/src/commonMain/composeResources/drawable/organization_logo_dark.png") to
                "8ce02296b054a855f399b42afbe8d03b1726f59e1eecd74247ccc705e0797c33",
            file("../composeApp/src/commonMain/composeResources/drawable/organization_logo_light.png") to
                "fdf874799bc43e24881994db6db932db8457ce7c3eae150c7e77622d6fbcc946",
            file("../composeApp/src/commonMain/composeResources/drawable/splash_cinematic_background.png") to
                "c6ffe94b366977223b27d3ec06701aab99f051ce4fbeba21067053c7ec6869c1",
        )
        expectedAssets.forEach { (asset, expectedHash) ->
            check(asset.exists() && asset.sha256() == expectedHash) {
                "ENPO product artwork is missing or differs from the authoritative legacy asset: ${asset.name}"
            }
        }
        val manifest = file("src/main/AndroidManifest.xml").readText()
        check("android:icon=\"@mipmap/ic_launcher\"" in manifest)
        check("android:roundIcon=\"@mipmap/ic_launcher_round\"" in manifest)
    }
}

tasks.named("preBuild").configure {
    dependsOn("verifyEnpoMigrationIdentity")
    dependsOn("verifyEnpoProductBranding")
}
