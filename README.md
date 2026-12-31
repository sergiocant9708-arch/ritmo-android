# Ritmo 🎵

App Android personal en Kotlin para descargar audio de YouTube y YouTube Music en formato **MP3 (320 / 192 kbps)** o **M4A original**, funcionando 100% en el celular (sin servidor).

Basada en [`youtubedl-android`](https://github.com/yausername/youtubedl-android) (`yt-dlp` + `ffmpeg` + `QuickJS`).

## Descarga directa (APK)

Ve a la sección **[Releases](https://github.com/sergiocant9708-arch/ritmo-android/releases)** y descarga el APK correspondiente a tu teléfono:

- **`app-arm64-v8a-release.apk`** — Para la mayoría de celulares Android modernos (64 bits).
- **`app-armeabi-v7a-release.apk`** — Para celulares Android antiguos (32 bits).

### Instalación y actualizaciones
1. Descarga el APK en tu Android.
2. Ábrelo y autoriza **«Instalar apps desconocidas»** cuando el sistema lo solicite.
3. Las actualizaciones desde **v1.2.0** en adelante se firman siempre con la misma clave privada, así que se instalan **encima sin desinstalar**.
4. Abre **Ritmo**, pega enlaces (hasta 30) o una playlist, o usa **Compartir → Ritmo** desde YouTube / YouTube Music.

## Características
- **Interfaz Futurista — Cyber Edition (`v1.7.0`):** paleta obsidiana cósmica + cian eléctrico + ultravioleta + magenta neón, tarjetas glassmórficas con bordes degradados, **onda de espectro holográfica en vivo** (reacciona a descargas activas), **atmósfera animada con retícula synth-horizon y partículas** (botón ✨ para activar/desactivar), telemetría de porcentaje en vivo, botón principal degradado e ícono orbital neón.
- **Descarga automática y sin duplicados (`v1.6.0`):** al pegar, compartir o escribir un enlace empieza a descargar solo (y encola nuevos enlaces si hay una descarga activa); si repites una canción te avisa que ya se descargó y bloquea la descarga.
- **Descargas de alta velocidad:** motor **`aria2c` (16 conexiones paralelas)** + `WifiLock` de baja latencia + lotes de 2 canciones en paralelo + velocidad en vivo (`MiB/s`) y fallback automático al descargador nativo.
- **Auto-actualización de `yt-dlp`:** se refresca automáticamente cada 24 h en segundo plano para evitar el límite de velocidad (~50 KB/s) de YouTube.
- **Diseño estudio oscuro en 2 pestañas:** **Descargar** y **Biblioteca** (con contador en vivo).
- **Carátulas reales y gestión completa:** miniaturas incrustadas reales, artista, buscador instantáneo y menú para **reproducir, compartir o eliminar** canciones.
- **Reparar carátulas:** herramienta integrada para corregir la etiqueta interna de álbum de canciones antiguas agrupadas bajo `Ritmo` sin perder calidad.
- **Descargas en segundo plano:** usa un servicio en primer plano (`Foreground Service` + `WakeLock`) con notificación de progreso y botón **Cancelar**, para que siga descargando aunque cambies de app o apagues la pantalla.
- **Sin límite de uso:** sin límites diarios, suscripciones ni cuentas (puedes descargar todos los lotes que quieras).
- **Hasta 30 canciones por lote:** pega varios enlaces (uno por línea) o una **playlist** de YouTube / YouTube Music.
- Formatos: `MP3 320 kbps`, `MP3 192 kbps` y `M4A original`.
- Incrustación opcional de carátula y metadatos (álbum único por canción).
- Guardado automático en `Música/Ritmo` mediante `MediaStore` (compatible con Android 7.0 a 15).
- Botón **«Actualizar»** integrado para actualizar `yt-dlp` desde la misma app.

## Compilar desde el código fuente
Requisitos: JDK 17+, Android SDK (`compileSdk 35`, `build-tools 35.0.0`), Gradle 8.8.

```bash
gradle assembleDebug
```

Los APKs se generan en `app/build/outputs/apk/debug/`.

## Nota
Proyecto pensado exclusivamente para **uso personal y educativo**. Respeta los derechos de autor y los términos de servicio de cada plataforma.
