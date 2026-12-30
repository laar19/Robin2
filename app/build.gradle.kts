import java.net.URI
import java.security.MessageDigest
import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.roborazzi)
}

android {
  namespace = "com.robin.app"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    applicationId = "com.robin.app"
    minSdk = 24
    targetSdk = 36
    versionCode = 18
    versionName = "3.0.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    ndk {
      abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
    }
  }

  signingConfigs {
    create("release") {
      // 1. Read from keystore.properties if present
      val keystorePropsFile = rootProject.file("keystore.properties")
      val keystoreProps = Properties()
      if (keystorePropsFile.exists()) {
        keystoreProps.load(keystorePropsFile.inputStream())
      }

      val envOrProp = { name: String ->
        System.getenv(name) ?: keystoreProps.getProperty(name)
      }

      val keystorePath = envOrProp("KEYSTORE_PATH")
      val storePwd = envOrProp("STORE_PASSWORD")
      val kAlias = envOrProp("KEY_ALIAS")
      val keyPwd = envOrProp("KEY_PASSWORD")

      val missing = mutableListOf<String>()
      if (keystorePath.isNullOrBlank()) missing.add("KEYSTORE_PATH")
      if (storePwd.isNullOrBlank()) missing.add("STORE_PASSWORD")
      if (kAlias.isNullOrBlank()) missing.add("KEY_ALIAS")
      if (keyPwd.isNullOrBlank()) missing.add("KEY_PASSWORD")

      val sFile = if (!keystorePath.isNullOrBlank()) file(keystorePath) else null
      if (sFile != null && sFile.exists() && missing.isEmpty()) {
        storeFile = sFile
        storePassword = storePwd
        keyAlias = kAlias
        keyPassword = keyPwd
      } else {
        // Only fail when running release assemble/bundle tasks
        gradle.taskGraph.whenReady {
          val hasReleaseTask = allTasks.any { task ->
            task.name.contains("Release", ignoreCase = true) &&
                    (task.name.startsWith("assemble") || task.name.startsWith("bundle"))
          }
          if (hasReleaseTask) {
            val fileMsg = if (sFile != null && !sFile.exists()) " [Archivo '$keystorePath' no existe]" else ""
            throw org.gradle.api.GradleException(
              "Fallo de firma release: faltan credenciales requeridas o archivo de keystore inválido: ${missing.joinToString()}$fileMsg. Configura keystore.properties o variables de entorno."
            )
          }
        }
      }
    }
    val customDebugKeystore = file("${rootDir}/debug.keystore")
    if (customDebugKeystore.exists()) {
      create("debugConfig") {
        storeFile = customDebugKeystore
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      val customDebugKeystore = file("${rootDir}/debug.keystore")
      signingConfig = if (customDebugKeystore.exists()) {
        signingConfigs.getByName("debugConfig")
      } else {
        signingConfigs.getByName("debug")
      }
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }

  sourceSets {
    getByName("test").assets.directories.add("$projectDir/schemas")
    getByName("debug").assets.directories.add("$projectDir/schemas")
  }

  val isReleaseTask = gradle.startParameter.taskNames.any {
    it.contains("Release", ignoreCase = true)
  }

  splits {
    abi {
      isEnable = isReleaseTask
      reset()
      include("arm64-v8a", "armeabi-v7a", "x86_64")
      isUniversalApk = true
    }
  }
}

// Some unused dependencies are commented out below instead of being removed.
dependencies {
  implementation(platform(libs.androidx.compose.bom))
  implementation(platform(libs.firebase.bom))
  // implementation(libs.accompanist.permissions)
  implementation(libs.androidx.activity.compose)
  // implementation(libs.androidx.camera.camera2)
  // implementation(libs.androidx.camera.core)
  // implementation(libs.androidx.camera.lifecycle)
  // implementation(libs.androidx.camera.view)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.navigation.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  // implementation(libs.coil.compose)
  implementation(libs.converter.moshi)
  // implementation(libs.firebase.ai)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.androidx.work.runtime.ktx)
  implementation(libs.vosk.android)
  implementation("net.java.dev.jna:jna:5.13.0@aar")
  // Pinned to 1.13.8: last release with espeak-ng built in (required by Piper TTS).
  // DO NOT upgrade to 2.x without replacing the phonemizer (2.x removed espeak-ng and ignores dataDir).
  val sherpaVersion = "1.13.8"
  val sherpaFileName = "sherpa-onnx-$sherpaVersion.aar"
  val expectedSherpaSha256 = "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"
  fun sha256Hex(target: java.io.File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    target.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buffer)
        if (read <= 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  val localSherpaAar = file("libs/$sherpaFileName")
  val buildSherpaAar = layout.buildDirectory.file("sherpa-libs/$sherpaFileName").get().asFile
  val sherpaAarFile = if (localSherpaAar.exists()) localSherpaAar else buildSherpaAar
  if (!sherpaAarFile.exists()) {
    sherpaAarFile.parentFile.mkdirs()
    val tmpFile = File(sherpaAarFile.parentFile, "$sherpaFileName.tmp")
    try {
      URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/$sherpaFileName")
        .toURL().openStream().use { input ->
          tmpFile.outputStream().use { output -> input.copyTo(output) }
        }
      val actualSha256 = sha256Hex(tmpFile)
      if (!actualSha256.equals(expectedSherpaSha256, ignoreCase = true)) {
        tmpFile.delete()
        throw org.gradle.api.GradleException(
          "SHA-256 inválido para $sherpaFileName descargado. Esperado: $expectedSherpaSha256, obtenido: $actualSha256."
        )
      }
      if (!tmpFile.renameTo(sherpaAarFile)) {
        tmpFile.copyTo(sherpaAarFile, overwrite = true)
        tmpFile.delete()
      }
    } catch (e: Exception) {
      tmpFile.delete()
      throw e
    }
  } else {
    val actualSha256 = sha256Hex(sherpaAarFile)
    if (!actualSha256.equals(expectedSherpaSha256, ignoreCase = true)) {
      if (sherpaAarFile == buildSherpaAar) {
        sherpaAarFile.delete()
      }
      throw org.gradle.api.GradleException(
        "SHA-256 inválido para ${sherpaAarFile.path}. Esperado: $expectedSherpaSha256, obtenido: $actualSha256."
      )
    }
  }
  implementation(files(sherpaAarFile))
  implementation(libs.commons.compress)
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  // implementation(libs.play.services.location)
  implementation(libs.retrofit)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.mockwebserver)
  testImplementation(libs.room.testing)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(libs.roborazzi.junit.rule)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
  "ksp"(libs.moshi.kotlin.codegen)
}

ksp {
  arg("room.schemaLocation", "$projectDir/schemas")
}
