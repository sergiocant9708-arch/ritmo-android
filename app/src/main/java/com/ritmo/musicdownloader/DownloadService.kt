package com.ritmo.musicdownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class DownloadState(
    val isRunning: Boolean = false,
    val progress: Int = -1,
    val statusText: String = "",
    val savedCount: Int = 0,
    val finishEventId: Long = 0L,
    val finishMessage: String? = null,
    val finishIsError: Boolean = false,
    val clearInputOnSuccess: Boolean = false
)

class DownloadService : Service() {

    companion object {
        const val MAX_BATCH_SIZE = 30
        const val ACTION_START = "com.ritmo.musicdownloader.ACTION_START"
        const val ACTION_CANCEL = "com.ritmo.musicdownloader.ACTION_CANCEL"

        private const val EXTRA_URLS = "extra_urls"
        private const val EXTRA_EXT = "extra_ext"
        private const val EXTRA_QUALITY = "extra_quality"
        private const val EXTRA_FORMAT_LABEL = "extra_format_label"
        private const val EXTRA_METADATA = "extra_metadata"
        private const val EXTRA_PLAYLIST = "extra_playlist"
        private const val EXTRA_TRUNCATED = "extra_truncated"

        private const val CHANNEL_PROGRESS_ID = "ritmo_downloads"
        private const val CHANNEL_DONE_ID = "ritmo_downloads_done"
        private const val NOTIF_PROGRESS_ID = 1001
        private const val NOTIF_DONE_ID = 1002
        private const val WAKELOCK_TIMEOUT_MS = 60L * 60L * 1000L

        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "opus", "ogg", "flac", "webm", "aac")
        private val PLAYLIST_ITEM_REGEX = Regex("""Downloading item (\d+) of (\d+)""", RegexOption.IGNORE_CASE)

        private val _state = MutableStateFlow(DownloadState())
        val state: StateFlow<DownloadState> = _state.asStateFlow()

        fun createStartIntent(
            context: Context,
            urls: ArrayList<String>,
            formatExt: String,
            formatQuality: String,
            formatLabel: String,
            includeMetadata: Boolean,
            playlistSwitchOn: Boolean,
            truncatedCount: Int
        ): Intent = Intent(context, DownloadService::class.java).apply {
            action = ACTION_START
            putStringArrayListExtra(EXTRA_URLS, urls)
            putExtra(EXTRA_EXT, formatExt)
            putExtra(EXTRA_QUALITY, formatQuality)
            putExtra(EXTRA_FORMAT_LABEL, formatLabel)
            putExtra(EXTRA_METADATA, includeMetadata)
            putExtra(EXTRA_PLAYLIST, playlistSwitchOn)
            putExtra(EXTRA_TRUNCATED, truncatedCount)
        }

        fun createCancelIntent(context: Context): Intent =
            Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
            }

        fun isExplicitPlaylistUrl(url: String): Boolean {
            return url.contains("/playlist?", ignoreCase = true) ||
                (url.contains("list=", ignoreCase = true) &&
                    !url.contains("watch?", ignoreCase = true) &&
                    !url.contains("youtu.be/", ignoreCase = true))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null

    private var downloadJob: Job? = null
    @Volatile
    private var activeProcessId: String? = null
    @Volatile
    private var isCanceledByUser = false
    private var lastNotificationUpdateMs = 0L

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelActiveDownload()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                if (downloadJob?.isActive == true) {
                    return START_NOT_STICKY
                }
                val urls = intent.getStringArrayListExtra(EXTRA_URLS).orEmpty()
                if (urls.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val ext = intent.getStringExtra(EXTRA_EXT) ?: "mp3"
                val quality = intent.getStringExtra(EXTRA_QUALITY) ?: "320K"
                val label = intent.getStringExtra(EXTRA_FORMAT_LABEL) ?: "MP3 320 kbps"
                val includeMetadata = intent.getBooleanExtra(EXTRA_METADATA, true)
                val playlistSwitchOn = intent.getBooleanExtra(EXTRA_PLAYLIST, false)
                val truncatedCount = intent.getIntExtra(EXTRA_TRUNCATED, 0)

                startInForeground("Preparando motor de audio…", -1)
                acquireWakeLock()
                runBatch(
                    urls = urls,
                    formatExt = ext,
                    formatQuality = quality,
                    formatLabel = label,
                    includeMetadata = includeMetadata,
                    playlistSwitchOn = playlistSwitchOn,
                    truncatedCount = truncatedCount
                )
            }
            else -> {
                if (downloadJob?.isActive != true) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 dataSync foreground service timeout safety net
        cancelActiveDownload()
        stopSelf()
    }

    override fun onDestroy() {
        cancelActiveDownload()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun runBatch(
        urls: List<String>,
        formatExt: String,
        formatQuality: String,
        formatLabel: String,
        includeMetadata: Boolean,
        playlistSwitchOn: Boolean,
        truncatedCount: Int
    ) {
        isCanceledByUser = false
        updateProgressState("Preparando motor de audio…", -1, forceNotification = true, savedCount = 0)

        downloadJob = serviceScope.launch {
            val batchDir = File(getExternalFilesDir(null), "work/${UUID.randomUUID()}")
            var totalSaved = 0
            var failedUrls = 0
            var lastErrorMsg = ""
            var lastSavedTitle = ""

            try {
                RitmoApp.ensureEngineReady(applicationContext)
                if (!batchDir.exists()) batchDir.mkdirs()

                for ((index, url) in urls.withIndex()) {
                    if (isCanceledByUser || totalSaved >= MAX_BATCH_SIZE) break

                    val remainingQuota = MAX_BATCH_SIZE - totalSaved
                    val isPlaylist = isExplicitPlaylistUrl(url) ||
                        (playlistSwitchOn && url.contains("list=", ignoreCase = true))

                    val itemDir = File(batchDir, "item-$index")
                    if (!itemDir.exists()) itemDir.mkdirs()

                    val batchLabel = if (urls.size > 1) {
                        "Canción ${index + 1} de ${urls.size}"
                    } else if (isPlaylist) {
                        "Playlist (máx. $remainingQuota)"
                    } else {
                        "Obteniendo audio"
                    }

                    updateProgressState("$batchLabel · $formatLabel…", -1, forceNotification = true, savedCount = totalSaved)

                    val processId = "ritmo-${UUID.randomUUID()}"
                    activeProcessId = processId

                    try {
                        val producedFiles = withContext(Dispatchers.IO) {
                            runYtDlpWithFallback(
                                url = url,
                                workDir = itemDir,
                                formatExt = formatExt,
                                formatQuality = formatQuality,
                                includeMetadata = includeMetadata,
                                isPlaylist = isPlaylist,
                                maxItems = remainingQuota,
                                batchLabel = batchLabel,
                                processId = processId,
                                savedSoFar = totalSaved
                            )
                        }

                        if (producedFiles.isEmpty()) {
                            failedUrls++
                            lastErrorMsg = "No se generó audio."
                        } else {
                            updateProgressState(
                                "Guardando ${producedFiles.size} archivo(s) en Música/Ritmo…",
                                -1,
                                forceNotification = true,
                                savedCount = totalSaved
                            )
                            for (file in producedFiles) {
                                if (totalSaved >= MAX_BATCH_SIZE) break
                                val saved = withContext(Dispatchers.IO) {
                                    MediaPublisher.publishAudio(applicationContext, file)
                                }
                                totalSaved++
                                lastSavedTitle = saved.title
                            }
                            _state.value = _state.value.copy(savedCount = totalSaved)
                        }
                    } catch (ce: CancellationException) {
                        totalSaved += publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved)
                        throw ce
                    } catch (e: Exception) {
                        val partial = publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved)
                        totalSaved += partial
                        if (isCanceledByUser) break
                        if (partial == 0) {
                            failedUrls++
                            lastErrorMsg = e.message.orEmpty()
                        }
                        _state.value = _state.value.copy(savedCount = totalSaved)
                    } finally {
                        activeProcessId = null
                        withContext(Dispatchers.IO) {
                            runCatching { itemDir.deleteRecursively() }
                        }
                    }
                }

                val (finalMsg, isError, clearInput) = when {
                    isCanceledByUser -> {
                        val msg = if (totalSaved > 0) {
                            "Descarga cancelada. Se guardaron $totalSaved canción(es) en Música/Ritmo."
                        } else {
                            "Descarga cancelada."
                        }
                        Triple(msg, false, false)
                    }
                    totalSaved > 0 -> {
                        val extraError = if (failedUrls > 0) " ($failedUrls enlace(s) con error)" else ""
                        val extraTrim = if (truncatedCount > 0) " · Se procesaron los primeros $MAX_BATCH_SIZE." else ""
                        val msg = if (totalSaved == 1 && urls.size == 1 && failedUrls == 0) {
                            "¡Listo! Guardada: $lastSavedTitle"
                        } else {
                            "¡Listo! $totalSaved canción(es) guardada(s) en Música/Ritmo$extraError$extraTrim"
                        }
                        Triple(msg, false, failedUrls == 0)
                    }
                    else -> Triple(formatFriendlyError(lastErrorMsg), true, false)
                }

                finishBatch(finalMsg, isError, clearInput, totalSaved)
            } catch (_: CancellationException) {
                val msg = if (totalSaved > 0) {
                    "Descarga cancelada. Se guardaron $totalSaved canción(es) en Música/Ritmo."
                } else {
                    "Descarga cancelada."
                }
                finishBatch(msg, isError = false, clearInput = false, savedCount = totalSaved)
            } finally {
                activeProcessId = null
                withContext(Dispatchers.IO) {
                    runCatching { batchDir.deleteRecursively() }
                }
                releaseWakeLock()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun finishBatch(message: String, isError: Boolean, clearInput: Boolean, savedCount: Int) {
        _state.value = DownloadState(
            isRunning = false,
            progress = -1,
            statusText = "",
            savedCount = savedCount,
            finishEventId = System.currentTimeMillis(),
            finishMessage = message,
            finishIsError = isError,
            clearInputOnSuccess = clearInput
        )
        showCompletionNotification(message, isError)
    }

    private fun runYtDlpWithFallback(
        url: String,
        workDir: File,
        formatExt: String,
        formatQuality: String,
        includeMetadata: Boolean,
        isPlaylist: Boolean,
        maxItems: Int,
        batchLabel: String,
        processId: String,
        savedSoFar: Int
    ): List<File> {
        return try {
            executeYtDlp(
                url = url,
                workDir = workDir,
                formatExt = formatExt,
                formatQuality = formatQuality,
                includeMetadata = includeMetadata,
                embedThumbnail = includeMetadata,
                isPlaylist = isPlaylist,
                maxItems = maxItems,
                batchLabel = batchLabel,
                processId = processId,
                savedSoFar = savedSoFar
            )
        } catch (firstErr: Exception) {
            if (!isPlaylist && includeMetadata && !isCanceledByUser && firstErr !is CancellationException) {
                val existing = findCompletedAudioFiles(workDir)
                if (existing.isNotEmpty()) return existing
                updateProgressState("$batchLabel · Reintentando sin carátula…", -1, forceNotification = true, savedCount = savedSoFar)
                workDir.listFiles()?.forEach { it.delete() }
                executeYtDlp(
                    url = url,
                    workDir = workDir,
                    formatExt = formatExt,
                    formatQuality = formatQuality,
                    includeMetadata = true,
                    embedThumbnail = false,
                    isPlaylist = false,
                    maxItems = 1,
                    batchLabel = batchLabel,
                    processId = processId,
                    savedSoFar = savedSoFar
                )
            } else {
                val partial = findCompletedAudioFiles(workDir)
                if (partial.isNotEmpty()) partial else throw firstErr
            }
        }
    }

    private fun executeYtDlp(
        url: String,
        workDir: File,
        formatExt: String,
        formatQuality: String,
        includeMetadata: Boolean,
        embedThumbnail: Boolean,
        isPlaylist: Boolean,
        maxItems: Int,
        batchLabel: String,
        processId: String,
        savedSoFar: Int
    ): List<File> {
        val request = YoutubeDLRequest(url).apply {
            if (isPlaylist) {
                addOption("--yes-playlist")
                addOption("--playlist-end", maxItems.coerceIn(1, MAX_BATCH_SIZE).toString())
                addOption("--ignore-errors")
                addOption("--sleep-interval", "1")
                addOption("--max-sleep-interval", "2")
            } else {
                addOption("--no-playlist")
            }
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--force-overwrites")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
            addOption("--extractor-retries", "3")
            addOption("--retry-sleep", "exp=1:20")
            addOption("--extract-audio")
            addOption("--audio-format", formatExt)
            addOption("--audio-quality", formatQuality)
            if (includeMetadata) {
                addOption("--embed-metadata")
                // Keep real album when available (e.g. YouTube Music), otherwise fall back
                // to the song's own title so Android MediaStore doesn't group unrelated songs
                // under the parent folder name "Ritmo" and mix up their cover art.
                addOption("--parse-metadata", "%(album,title)s:%(meta_album)s")
                addOption("--parse-metadata", "%(artist,uploader,channel)s:%(meta_artist)s")
                addOption("--parse-metadata", "%(release_year,upload_date)s:%(meta_date)s")
            }
            if (embedThumbnail) {
                addOption("--embed-thumbnail")
                addOption("--convert-thumbnails", "jpg")
            }
            addOption("-o", "${workDir.absolutePath}/%(title).120s.%(ext)s")
        }

        var currentPlaylistItem = 0
        var totalPlaylistItems = 0

        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            val match = PLAYLIST_ITEM_REGEX.find(line)
            if (match != null) {
                currentPlaylistItem = match.groupValues[1].toIntOrNull() ?: currentPlaylistItem
                totalPlaylistItems = match.groupValues[2].toIntOrNull() ?: totalPlaylistItems
            }

            val prefix = if (isPlaylist && totalPlaylistItems > 0) {
                "Playlist $currentPlaylistItem/$totalPlaylistItems"
            } else {
                batchLabel
            }

            when {
                progress >= 0f -> {
                    val pct = progress.toInt().coerceIn(0, 100)
                    val etaText = if (etaInSeconds > 0) " · ~${etaInSeconds}s" else ""
                    updateProgressState("$prefix · $pct%$etaText", pct, forceNotification = false, savedCount = savedSoFar)
                }
                line.contains("ExtractAudio", ignoreCase = true) || line.contains("ffmpeg", ignoreCase = true) -> {
                    updateProgressState("$prefix · Convirtiendo a ${formatExt.uppercase()}…", -1, forceNotification = false, savedCount = savedSoFar)
                }
                line.contains("EmbedThumbnail", ignoreCase = true) -> {
                    updateProgressState("$prefix · Incrustando carátula…", -1, forceNotification = false, savedCount = savedSoFar)
                }
                match != null -> {
                    updateProgressState("$prefix · Preparando…", -1, forceNotification = true, savedCount = savedSoFar)
                }
            }
        }

        return findCompletedAudioFiles(workDir)
    }

    private fun updateProgressState(
        text: String,
        progress: Int,
        forceNotification: Boolean,
        savedCount: Int
    ) {
        _state.value = _state.value.copy(
            isRunning = true,
            progress = progress,
            statusText = text,
            savedCount = savedCount
        )

        val now = System.currentTimeMillis()
        if (forceNotification || now - lastNotificationUpdateMs >= 450L) {
            lastNotificationUpdateMs = now
            runCatching {
                notificationManager.notify(NOTIF_PROGRESS_ID, buildProgressNotification(text, progress))
            }
        }
    }

    private fun cancelActiveDownload() {
        isCanceledByUser = true
        val pid = activeProcessId
        activeProcessId = null
        if (pid != null) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
        downloadJob?.cancel()
    }

    private fun findCompletedAudioFiles(workDir: File): List<File> {
        return workDir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    file.length() > 0L &&
                    file.extension.lowercase() in AUDIO_EXTENSIONS &&
                    !file.name.contains(".temp.", ignoreCase = true)
            }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
    }

    private suspend fun publishCompletedFilesQuietly(workDir: File, limit: Int): Int {
        if (limit <= 0) return 0
        var savedCount = 0
        withContext(Dispatchers.IO) {
            val files = findCompletedAudioFiles(workDir).take(limit)
            for (file in files) {
                runCatching {
                    MediaPublisher.publishAudio(applicationContext, file)
                    savedCount++
                }
            }
        }
        return savedCount
    }

    private fun formatFriendlyError(msg: String): String {
        return when {
            msg.contains("Unable to resolve host", true) || msg.contains("Network", true) ->
                "Sin conexión a internet. Verifica tu red."
            msg.contains("Private video", true) ->
                "Este video es privado y no se puede descargar."
            msg.contains("Sign in to confirm", true) || msg.contains("429", true) ->
                "YouTube pidió verificación o limitó temporalmente tu red. Prueba «Actualizar» arriba o espera unos minutos."
            else ->
                "No se pudo descargar. Prueba pulsar «Actualizar» arriba.\nDetalle: ${msg.take(180)}"
        }
    }

    private fun startInForeground(text: String, progress: Int) {
        val notification = buildProgressNotification(text, progress)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROGRESS_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NOTIF_PROGRESS_ID)
    }

    private fun buildProgressNotification(text: String, progress: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            createCancelIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle("Ritmo · Descargando música")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .setProgress(100, if (progress >= 0) progress else 0, progress < 0)
            .addAction(0, "Cancelar", cancelIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun showCompletionNotification(message: String, isError: Boolean) {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isError) "Ritmo · Error en la descarga" else "Ritmo · Descarga completada"
        val notification = NotificationCompat.Builder(this, CHANNEL_DONE_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        runCatching {
            notificationManager.notify(NOTIF_DONE_ID, notification)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val progressChannel = NotificationChannel(
                CHANNEL_PROGRESS_ID,
                "Descargas en curso",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Muestra el progreso mientras Ritmo descarga música en segundo plano."
                setShowBadge(false)
            }
            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                "Descargas completadas",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Avisa cuando terminan tus descargas."
            }
            notificationManager.createNotificationChannel(progressChannel)
            notificationManager.createNotificationChannel(doneChannel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ritmo:DownloadWakeLock").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                runCatching { it.release() }
            }
        }
        wakeLock = null
    }
}
