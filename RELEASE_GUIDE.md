# Guía de Compilación de APK Firmada de Producción | Robin Assistant

Esta guía detalla los pasos técnicos para firmar y generar una APK o AAB de producción lista para distribución. La configuración de compilación de Gradle en Robin está protegida para **nunca incluir claves hardcodeadas** ni usar firmas por defecto en compilaciones de lanzamiento.

---

## 1. Funcionamiento del Sistema de Firmas en Gradle

En `app/build.gradle.kts`, la sección `signingConfigs` de release lee los parámetros desde el archivo local `keystore.properties` (ignorado por Git) o desde las variables de entorno del sistema CI/CD:

- `KEYSTORE_PATH`: Ruta al archivo `.jks` o `.keystore`.
- `STORE_PASSWORD`: Contraseña del KeyStore.
- `KEY_ALIAS`: Alias de la clave de firma.
- `KEY_PASSWORD`: Contraseña del alias de la clave.

> **Importante:** Si falta alguna de estas variables al ejecutar `assembleRelease` o `bundleRelease`, la compilación **fallará intencionalmente** con un mensaje explícito:
> `Fallo de firma release: faltan credenciales requeridas o archivo de keystore inválido...`
> Nunca se usará un fallback a `debug.keystore` para producción.

---

## 2. Configuración con `keystore.properties` (Desarrollo Local)

Crea un archivo llamado `keystore.properties` en la raíz del proyecto (este archivo está excluido en `.gitignore`):

```properties
KEYSTORE_PATH=/ruta/a/tu/upload-keystore.jks
STORE_PASSWORD=tu_contraseña_del_keystore
KEY_ALIAS=tu_alias
KEY_PASSWORD=tu_contraseña_del_alias
```

---

## 3. Generación del Almacén de Claves de Lanzamiento (Keystore)

Si aún no posees una clave de firma de producción, puedes generarla con `keytool`:

```bash
keytool -genkey -v -keystore my-upload-key.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
```

---

## 4. Comandos de Compilación

### Generar APK de Producción (con Minificación y Shrink Resources activados):
```bash
gradle :app:assembleRelease
```
*Salida:* `app/build/outputs/apk/release/app-release.apk`

### Generar Android App Bundle (AAB para Google Play):
```bash
gradle :app:bundleRelease
```
*Salida:* `app/build/outputs/bundle/release/app-release.aab`
