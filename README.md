# Robin — Asistente de Voz STT/TTS (Offline & Cloud) para Android

Robin es una aplicación Android en Kotlin + Jetpack Compose orientada a **dictado por voz (Speech-to-Text)**, **síntesis de voz (Text-to-Speech)**, **transcripción de archivos de audio/vídeo** e **integración profunda con el sistema operativo** (teclado IME, burbuja flotante, mosaico rápido y servicio de accesibilidad).

---

## Qué hace la app

- **Dictado en app y por superficies del sistema**:
  - Pantalla principal STT con forma de onda reactiva al nivel RMS real del micrófono y soporte de reintento si falla la red.
  - **Teclado IME (`VoiceInputMethodService`)** para dictar en cualquier app (WhatsApp, Notas, navegador).
  - **Widget Flotante (`FloatingVoiceService`)** arrastrable sobre otras aplicaciones.
  - **Quick Settings Tile (`QuickTileVoiceService`)** en la barra de ajustes rápidos.
  - **Inyección por Accesibilidad (`VoiceAccessibilityService`)** para insertar el texto transcrito directamente en el campo enfocado.
- **Transcripción de archivos de audio y vídeo**:
  - Importación mediante Selector de Archivos o `ACTION_SEND` (compartir desde WhatsApp, Grabadora o Galería).
  - Decodificación por bloques a PCM 16 kHz mono usando `MediaExtractor` + `MediaCodec` (MP3, M4A, AAC, OGG/OPUS, WAV, MP4, WebM), con división automática de grabaciones largas en segmentos de ~5 minutos.
- **Síntesis de voz (TTS)** con control de velocidad, tono, caché LRU en disco (50 MB) y exportación/compartición de archivos WAV.
- **Historial persistente y exportable**:
  - Almacenamiento en **Room v2** (con migración no destructiva `1 -> 2`), búsqueda en vivo, filtros por motor/origen/favoritos, auto-limpieza configurable y exportación vía SAF a `.txt`, `.srt` y `.json`.
- **Almacenamiento seguro**:
  - Preferencias en **Jetpack DataStore** (migradas desde `SharedPreferences`) y claves API cifradas con **AES-256-GCM en Android Keystore** (`SecureStorage`).

---

## Motores reales disponibles

### Speech-to-Text (STT)
| Motor | Modo | Streaming | Notas de implementación |
| :--- | :--- | :--- | :--- |
| **Android SpeechRecognizer** | Sistema (Online/Offline según dispositivo) | Sí | Usa `android.speech.SpeechRecognizer` nativo (solo micrófono). |
| **Vosk** (`com.alphacephei:vosk-android:0.3.47`) | 100% Offline | Sí | Modelos descargables bajo demanda (`vosk-model-small-es-0.42`, `vosk-model-small-en-us-0.15`) con verificación SHA-256 y extracción segura. |
| **Whisper Local** (`sherpa-onnx` 2.0.1) | 100% Offline | No (archivo completo) | Ejecuta `OfflineRecognizer` ONNX (`sherpa-onnx-whisper-tiny`) con verificación previa de RAM libre. |
| **Whisper API** | Cloud / Servidor propio | No (archivo WAV) | Cliente OkHttp + Moshi con `multipart/form-data`, soporte para OpenAI (`whisper-1`) y servidores propios (`faster-whisper` / `whisper.cpp`). Exige `https://` salvo IPs locales/privadas. |
| **Gemini Cloud** | Cloud | Post-procesado de texto | Refinamiento/traducción opcional mediante header `x-goog-api-key` (nunca en URL). |

### Text-to-Speech (TTS)
| Motor | Modo | Notas de implementación |
| :--- | :--- | :--- |
| **Android TextToSpeech** | Sistema | Usa el motor TTS del dispositivo con ajuste de velocidad y tono. |
| **Piper Neural** (`sherpa-onnx` 2.0.1) | 100% Offline | Voces VITS/Piper descargables (`es_ES-sharvard-medium`, `en_US-lessac-medium`), reproducción por `AudioTrack`, caché LRU de 50 MB y exportación a WAV. |

---

## Cómo compilar

### Requisitos previos
- **JDK 17**
- **Android SDK** (`compileSdk 36`, `minSdk 24`, `targetSdk 36`)
- Dependencia nativa **sherpa-onnx AAR** (`app/libs/sherpa-onnx-2.0.1.aar`), descargable desde el release oficial:
  ```bash
  mkdir -p app/libs
  curl -L -o app/libs/sherpa-onnx-2.0.1.aar \
    https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.1/sherpa-onnx-2.0.1.aar
  ```

### Comandos Gradle
```bash
# Compilar APK Debug
./gradlew assembleDebug

# Ejecutar Android Lint y pruebas unitarias / Robolectric
./gradlew lint testDebugUnitTest
```

---

## Cómo firmar (Release)

La configuración `signingConfigs.release` en `app/build.gradle.kts` lee credenciales desde **`keystore.properties`** (en la raíz del proyecto, excluido de Git) o desde **variables de entorno** (usadas también en CI).

### Opción 1: Local con `keystore.properties`
1. Genera tu keystore si aún no tienes uno:
   ```bash
   keytool -genkey -v -keystore release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias robin
   ```
2. Crea `keystore.properties` en la raíz:
   ```properties
   KEYSTORE_PATH=../release.jks
   STORE_PASSWORD=tu_store_password
   KEY_ALIAS=robin
   KEY_PASSWORD=tu_key_password
   ```
3. Compila el release firmado (genera APKs divididos por ABI `arm64-v8a`, `armeabi-v7a`, `x86_64` y universal):
   ```bash
   ./gradlew assembleRelease
   ```

### Opción 2: CI/CD en GitHub Actions (`.github/workflows/android.yml`)
Al crear un tag `v*` (por ejemplo `v3.0.0`), el workflow publica automáticamente un **GitHub Release** con el APK firmado si están configurados estos Repository Secrets:
- `KEYSTORE_BASE64`: archivo `.jks` codificado en Base64 (`base64 -w0 release.jks`)
- `STORE_PASSWORD`: contraseña del keystore
- `KEY_ALIAS`: alias de la clave
- `KEY_PASSWORD`: contraseña de la clave

---

## Tabla de permisos y justificación

| Permiso (`AndroidManifest.xml`) | Tipo | Justificación |
| :--- | :--- | :--- |
| `android.permission.RECORD_AUDIO` | Tiempo de ejecución | Captura de voz del micrófono para dictado en vivo y grabación WAV hacia los motores STT (Android, Vosk, Whisper). |
| `android.permission.INTERNET` | Normal | Conexión a APIs cloud (Whisper API, Gemini Cloud) cuando el usuario las selecciona y descarga bajo demanda de modelos Vosk/Whisper/Piper. |
| `android.permission.ACCESS_NETWORK_STATE` | Normal | Comprobar disponibilidad de red y respetar la preferencia **"Descargar solo por Wi-Fi"** en `WorkManager` (`NetworkType.UNMETERED`). |
| `android.permission.MODIFY_AUDIO_SETTINGS` | Normal | Gestión de `AudioFocus` durante grabación y reproducción TTS. |
| `android.permission.SYSTEM_ALERT_WINDOW` | Especial | Mostrar la burbuja flotante de dictado sobre otras apps (`FloatingVoiceService`). |
| `android.permission.FOREGROUND_SERVICE` | Normal | Mantener activos los servicios en primer plano sin ser cerrados por el sistema. |
| `android.permission.FOREGROUND_SERVICE_MICROPHONE` | Normal | Requerido en Android 14+ para que `FloatingVoiceService` capture audio mientras está superpuesto en pantalla. |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | Normal | Requerido por `WorkManager` (`ModelDownloadWorker`) para descargar modelos grandes en segundo plano con notificación persistente. |
| `android.permission.POST_NOTIFICATIONS` | Tiempo de ejecución (API 33+) | Mostrar progreso de descarga de modelos y estado del servicio flotante. |
| `android.permission.VIBRATE` | Normal | Feedback háptico sutil al iniciar o detener el dictado rápido desde teclado/widget. |
