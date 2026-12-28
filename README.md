# Ritmo 🎵

App Android personal en Kotlin para descargar audio de YouTube y YouTube Music en formato **MP3 (320 / 192 kbps)** o **M4A original**, funcionando 100% en el celular (sin servidor).

Basada en [`youtubedl-android`](https://github.com/yausername/youtubedl-android) (`yt-dlp` + `ffmpeg` + `QuickJS`).

## Descarga directa (APK)

Ve a la sección **[Releases](https://github.com/sergiocant9708-arch/ritmo-android/releases)** y descarga el APK correspondiente a tu teléfono:

- **`app-arm64-v8a-debug.apk`** — Para la mayoría de celulares Android modernos (64 bits).
- **`app-armeabi-v7a-debug.apk`** — Para celulares Android antiguos (32 bits).

### Instalación
1. Descarga el APK en tu Android.
2. Ábrelo y autoriza **«Instalar apps desconocidas»** cuando el sistema lo solicite.
3. Abre **Ritmo**, pega un enlace o usa **Compartir → Ritmo** desde YouTube / YouTube Music.

## Características
- **Sin límite de uso:** sin límites diarios, suscripciones ni cuentas (puedes descargar todos los lotes que quieras).
- **Hasta 30 canciones por lote:** pega varios enlaces (uno por línea) o una **playlist** de YouTube / YouTube Music.
- Interfaz oscura en español con progreso en tiempo real por canción y botón **Cancelar** (conservando las canciones que ya terminaron).
- Formatos: `MP3 320 kbps`, `MP3 192 kbps` y `M4A original`.
- Incrustación opcional de carátula y metadatos (con reintento automático sin carátula si un video da error).
- Guardado automático en `Música/Ritmo` mediante `MediaStore` (compatible con Android 7.0 a 15).
- Lista de canciones descargadas con botón para reproducir.
- Botón **«Actualizar»** integrado para actualizar `yt-dlp` desde la misma app.

## Compilar desde el código fuente
Requisitos: JDK 17+, Android SDK (`compileSdk 35`, `build-tools 35.0.0`), Gradle 8.8.

```bash
gradle assembleDebug
```

Los APKs se generan en `app/build/outputs/apk/debug/`.

## Nota
Proyecto pensado exclusivamente para **uso personal y educativo**. Respeta los derechos de autor y los términos de servicio de cada plataforma.
