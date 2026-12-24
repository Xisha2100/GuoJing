import java.net.URI
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val releaseApiUrl = providers.gradleProperty("GUOJING_API_BASE_URL")
val signingValues = listOf("STORE_FILE", "STORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
    .associateWith { providers.environmentVariable("GUOJING_SIGNING_$it").orNull }

// Bundle only a single public client issuer, never use it to trust a server.
val clientAuthority = providers.gradleProperty("GUOJING_CLIENT_CA_FILE").orNull?.let { path ->
    val pem = file(path).readText().trim()
    require(pem.length <= 16384 && Regex(
        """-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----""",
    ).matches(pem)) { "Expected one public CA certificate in PEM format" }
    val cert = CertificateFactory.getInstance("X.509")
        .generateCertificate(pem.byteInputStream()) as X509Certificate
    cert.checkValidity()
    require(cert.basicConstraints >= 0 && cert.keyUsage?.getOrNull(5) != false) {
        "Invalid client CA certificate"
    }
    Base64.getEncoder().encodeToString(cert.encoded)
}.orEmpty()

fun validOrigin(value: String): Boolean {
    val url = runCatching { URI(value) }.getOrNull() ?: return false
    return url.scheme == "https" && url.host != null && url.host.contains('.') &&
        !url.host.endsWith(".invalid", ignoreCase = true) &&
        url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null &&
        (url.path.isNullOrEmpty() || url.path == "/") &&
        (url.port == -1 || url.port in 1..65535)
}

val validateReleaseConfiguration by tasks.registering {
    // Capture plain values only. Task actions must not access the Gradle script or project.
    val originOK = validOrigin(releaseApiUrl.orNull.orEmpty())
    val hasAuthority = clientAuthority.isNotEmpty()
    val hasCredentials = signingValues.values.all { !it.isNullOrBlank() }
    val keystore = signingValues["STORE_FILE"]?.let { file(it) }
    doLast {
        require(originOK) { "Release requires GUOJING_API_BASE_URL with a real HTTPS origin" }
        require(hasAuthority) { "Release requires GUOJING_CLIENT_CA_FILE" }
        require(hasCredentials) { "Release requires all GUOJING_SIGNING_* environment variables" }
        require(keystore?.isFile == true) { "Signing keystore missing" }
    }
}
tasks.configureEach {
    if (name == "preReleaseBuild") dependsOn(validateReleaseConfiguration)
}

android {
    namespace = "com.xisha.guojing"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.xisha.guojing"
        minSdk = 30
        targetSdk = 37
        versionCode = 2
        versionName = "0.2.0"
        buildConfigField("String", "CLIENT_CA_DER", "\"$clientAuthority\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signingValues.values.all { !it.isNullOrBlank() }) {
            create("release") {
                storeFile = file(requireNotNull(signingValues["STORE_FILE"]))
                storePassword = signingValues["STORE_PASSWORD"]
                keyAlias = signingValues["KEY_ALIAS"]
                keyPassword = signingValues["KEY_PASSWORD"]
            }
        }
    }

    buildTypes {
        debug {
            val apiBaseUrl = providers.gradleProperty("GUOJING_DEBUG_API_BASE_URL")
                .orNull?.also { require(validOrigin(it)) { "Debug requires an HTTPS API origin" } }
                ?: "https://api.invalid"
            buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            val apiBaseUrl = providers.gradleProperty("GUOJING_API_BASE_URL")
                .getOrElse("https://api.invalid")
            buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
