package com.ritmo.musicdownloader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class DownloadState(
    val isRunning: Boolean = false,
    val progress: Int = -1,
    val statusText: String = "",
    val savedCount: Int = 0,
    val duplicateCount: Int = 0,
    val finishEventId: Long = 0L,
    val finishMessage: String? = null,
    val finishIsError: Boolean = false,
    val clearInputOnSuccess: Boolean = false
)

class DownloadService : Service() {

    companion object {
        const val MAX_BATCH_SIZE = 30
        private const val PARALLEL_BATCH_DOWNLOADS = 2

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
        private val YTDLP_SPEED_REGEX = Regex("""at\s+([0-9.]+\s*[KMG]i?B/s)""", RegexOption.IGNORE_CASE)
        private val ARIA_DL_REGEX = Regex("""DL:([0-9.]+\s*[KMG]i?B)""", RegexOption.IGNORE_CASE)
        private val ARIA_PCT_REGEX = Regex("""\((\d{1,3})%\)""")
        private val ARIA_ETA_REGEX = Regex("""ETA:([0-9hms]+)""", RegexOption.IGNORE_CASE)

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
    private var wifiLock: WifiManager.WifiLock? = null

    private var downloadJob: Job? = null
    private val activeProcessIds = ConcurrentHashMap.newKeySet<String>()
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

                startInForeground("Preparando descarga turbo…", -1)
                acquireLocks()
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
        cancelActiveDownload()
        stopSelf()
    }

    override fun onDestroy() {
        cancelActiveDownload()
        releaseLocks()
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
        updateProgressState("Preparando motor de alta velocidad…", -1, forceNotification = true, savedCount = 0)

        downloadJob = serviceScope.launch {
            val batchDir = File(getExternalFilesDir(null), "work/${UUID.randomUUID()}")
            val totalSaved = AtomicInteger(0)
            val failedUrls = AtomicInteger(0)
            val completedUrls = AtomicInteger(0)
            val duplicateCount = AtomicInteger(0)
            val lastErrorMsg = java.util.concurrent.atomic.AtomicReference("")
            val lastSavedTitle = java.util.concurrent.atomic.AtomicReference("")
            val lastDuplicateTitle = java.util.concurrent.atomic.AtomicReference("")
            val existingTitles = ConcurrentHashMap.newKeySet<String>()
            val itemProgressMap = ConcurrentHashMap<Int, Int>()
            val itemSpeedMap = ConcurrentHashMap<Int, String>()
            val itemPhaseMap = ConcurrentHashMap<Int, String>()
            val maxOverallPct = AtomicInteger(0)

            fun publishAggregateProgress(
                fallbackLabel: String,
                forceNotification: Boolean
            ) {
                val totalUrls = urls.size.coerceAtLeast(1)
                val sum = (0 until totalUrls).sumOf { idx -> itemProgressMap[idx] ?: 0 }
                val rawOverall = (sum / totalUrls).coerceIn(0, 100)
                val monotonicOverall = maxOverallPct.accumulateAndGet(rawOverall) { prev, next ->
                    if (next > prev) next else prev
                }
                val savedNow = totalSaved.get()
                val activeSpeed = itemSpeedMap.values.lastOrNull { it.isNotBlank() }.orEmpty()
                val activeCount = itemPhaseMap.size
                val speedSuffix = if (activeSpeed.isNotEmpty()) " · $activeSpeed" else ""

                val text = when {
                    totalUrls > 1 -> {
                        val doneCount = completedUrls.get()
                        val parallelNote = if (activeCount > 1) " ($activeCount en paralelo)" else ""
                        "Lote: $doneCount/$totalUrls · $monotonicOverall%$parallelNote$speedSuffix"
                    }
                    else -> {
                        val phase = itemPhaseMap[0] ?: fallbackLabel
                        if (phase.contains("%")) phase else "$phase$speedSuffix"
                    }
                }

                updateProgressState(
                    text = text,
                    progress = if (monotonicOverall > 0) monotonicOverall else -1,
                    forceNotification = forceNotification,
                    savedCount = savedNow
                )
            }

            try {
                RitmoApp.ensureEngineReady(applicationContext)
                if (!batchDir.exists()) batchDir.mkdirs()

                withContext(Dispatchers.IO) {
                    MediaPublisher.listTracks(applicationContext).forEach { track ->
                        val norm = DownloadHistory.normalizeTitle(track.title)
                        if (norm.isNotBlank()) existingTitles.add(norm)
                    }
                }

                val hasMultipleSingleUrls = urls.size > 1 && urls.none {
                    isExplicitPlaylistUrl(it) || (playlistSwitchOn && it.contains("list=", ignoreCase = true))
                }
                val parallelism = if (hasMultipleSingleUrls) PARALLEL_BATCH_DOWNLOADS else 1
                val semaphore = Semaphore(parallelism)

                val jobs = urls.mapIndexed { index, url ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            if (isCanceledByUser || totalSaved.get() >= MAX_BATCH_SIZE) return@withPermit

                            val remainingQuota = (MAX_BATCH_SIZE - totalSaved.get()).coerceAtLeast(1)
                            val isPlaylist = isExplicitPlaylistUrl(url) ||
                                (playlistSwitchOn && url.contains("list=", ignoreCase = true))

                            // Block repeated single songs by canonical video ID / normalized URL
                            if (!isPlaylist) {
                                val alreadyTitle = DownloadHistory.findDownloadedTitleByUrl(applicationContext, url)
                                if (alreadyTitle != null) {
                                    duplicateCount.incrementAndGet()
                                    if (alreadyTitle.isNotBlank()) lastDuplicateTitle.set(alreadyTitle)
                                    completedUrls.incrementAndGet()
                                    itemProgressMap[index] = 100
                                    publishAggregateProgress(formatLabel, forceNotification = false)
                                    return@withPermit
                                }
                            }

                            val itemDir = File(batchDir, "item-$index")
                            if (!itemDir.exists()) itemDir.mkdirs()

                            val batchLabel = if (urls.size > 1) {
                                "Canción ${index + 1}/${urls.size}"
                            } else if (isPlaylist) {
                                "Playlist (máx. $remainingQuota)"
                            } else {
                                formatLabel
                            }

                            itemPhaseMap[index] = "$batchLabel · Conectando…"
                            publishAggregateProgress(batchLabel, forceNotification = true)

                            val processId = "ritmo-${UUID.randomUUID()}"
                            activeProcessIds.add(processId)

                            try {
                                val archiveSkipped = AtomicInteger(0)
                                val producedFiles = runYtDlpWithFallback(
                                    url = url,
                                    workDir = itemDir,
                                    formatExt = formatExt,
                                    formatQuality = formatQuality,
                                    includeMetadata = includeMetadata,
                                    isPlaylist = isPlaylist,
                                    maxItems = remainingQuota,
                                    batchLabel = batchLabel,
                                    processId = processId,
                                    savedSoFar = totalSaved,
                                    archiveSkipped = archiveSkipped,
                                    onItemProgress = { pct, phase, speed ->
                                        itemProgressMap.compute(index) { _, prev ->
                                            val clamped = pct.coerceIn(0, 96)
                                            if (prev == null || clamped > prev) clamped else prev
                                        }
                                        if (speed.isNotBlank()) {
                                            itemSpeedMap[index] = speed
                                        }
                                        itemPhaseMap[index] = phase
                                        publishAggregateProgress(batchLabel, forceNotification = false)
                                    }
                                )

                                if (archiveSkipped.get() > 0) {
                                    duplicateCount.addAndGet(archiveSkipped.get())
                                }

                                // Sync any playlist video ID -> title pairs into DownloadHistory
                                if (isPlaylist) {
                                    syncPlaylistMetaFile(itemDir)
                                }

                                if (producedFiles.isEmpty()) {
                                    if (archiveSkipped.get() == 0) {
                                        failedUrls.incrementAndGet()
                                        lastErrorMsg.set("No se generó audio.")
                                    } else {
                                        completedUrls.incrementAndGet()
                                        itemProgressMap[index] = 100
                                        itemSpeedMap.remove(index)
                                        itemPhaseMap.remove(index)
                                        publishAggregateProgress(batchLabel, forceNotification = true)
                                    }
                                } else {
                                    for (file in producedFiles) {
                                        if (totalSaved.get() >= MAX_BATCH_SIZE) break
                                        val normTitle = DownloadHistory.normalizeTitle(file.nameWithoutExtension)
                                        // Also catch duplicates from older app versions (pre-v1.6.0) by title
                                        if (normTitle.isNotBlank() && !existingTitles.add(normTitle)) {
                                            if (!isPlaylist) {
                                                DownloadHistory.recordDownloaded(
                                                    applicationContext,
                                                    url,
                                                    file.nameWithoutExtension
                                                )
                                            }
                                            duplicateCount.incrementAndGet()
                                            lastDuplicateTitle.set(file.nameWithoutExtension)
                                            runCatching { file.delete() }
                                            continue
                                        }
                                        val saved = MediaPublisher.publishAudio(applicationContext, file)
                                        val savedNorm = DownloadHistory.normalizeTitle(saved.title)
                                        if (savedNorm.isNotBlank()) existingTitles.add(savedNorm)
                                        if (!isPlaylist) {
                                            DownloadHistory.recordDownloaded(applicationContext, url, saved.title)
                                        }
                                        totalSaved.incrementAndGet()
                                        lastSavedTitle.set(saved.title)
                                    }
                                    completedUrls.incrementAndGet()
                                    itemProgressMap[index] = 100
                                    itemSpeedMap.remove(index)
                                    itemPhaseMap.remove(index)
                                    publishAggregateProgress(batchLabel, forceNotification = true)
                                }
                            } catch (ce: CancellationException) {
                                totalSaved.addAndGet(publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved.get()))
                                throw ce
                            } catch (e: Exception) {
                                val partial = publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved.get())
                                totalSaved.addAndGet(partial)
                                if (!isCanceledByUser) {
                                    if (partial == 0) {
                                        failedUrls.incrementAndGet()
                                        lastErrorMsg.set(e.message.orEmpty())
                                    } else {
                                        completedUrls.incrementAndGet()
                                    }
                                    itemProgressMap[index] = 100
                                    itemSpeedMap.remove(index)
                                    itemPhaseMap.remove(index)
                                    publishAggregateProgress(batchLabel, forceNotification = true)
                                }
                            } finally {
                                itemSpeedMap.remove(index)
                                itemPhaseMap.remove(index)
                                activeProcessIds.remove(processId)
                                runCatching { itemDir.deleteRecursively() }
                            }
                        }
                    }
                }

                jobs.awaitAll()

                val savedTotal = totalSaved.get()
                val failedTotal = failedUrls.get()
                val dupTotal = duplicateCount.get()
                val dupTitle = lastDuplicateTitle.get()
                val (finalMsg, isError, clearInput) = when {
                    isCanceledByUser -> {
                        val msg = if (savedTotal > 0) {
                            "Descarga cancelada. Se guardaron $savedTotal canción(es) en Música/Ritmo."
                        } else {
                            "Descarga cancelada."
                        }
                        Triple(msg, false, false)
                    }
                    savedTotal > 0 -> {
                        val extraDup = if (dupTotal > 0) " · $dupTotal repetida(s) omitida(s)" else ""
                        val extraError = if (failedTotal > 0) " ($failedTotal enlace(s) con error)" else ""
                        val extraTrim = if (truncatedCount > 0) " · Se procesaron los primeros $MAX_BATCH_SIZE." else ""
                        val msg = if (savedTotal == 1 && urls.size == 1 && failedTotal == 0 && dupTotal == 0) {
                            "¡Listo! Guardada: ${lastSavedTitle.get()}"
                        } else {
                            "¡Listo! $savedTotal canción(es) guardada(s) en Música/Ritmo$extraDup$extraError$extraTrim"
                        }
                        Triple(msg, false, failedTotal == 0)
                    }
                    dupTotal > 0 && failedTotal == 0 -> {
                        val msg = if (dupTotal == 1 && dupTitle.isNotBlank()) {
                            "«$dupTitle» ya se descargó anteriormente y no se puede volver a descargar."
                        } else if (dupTotal == 1) {
                            "Esta canción ya se descargó anteriormente y no se puede volver a descargar."
                        } else {
                            "Estas $dupTotal canciones ya se descargaron anteriormente y no se pueden volver a descargar."
                        }
                        Triple(msg, true, true)
                    }
                    else -> Triple(formatFriendlyError(lastErrorMsg.get()), true, false)
                }

                finishBatch(finalMsg, isError, clearInput, savedTotal, dupTotal)
            } catch (_: CancellationException) {
                val savedTotal = totalSaved.get()
                val msg = if (savedTotal > 0) {
                    "Descarga cancelada. Se guardaron $savedTotal canción(es) en Música/Ritmo."
                } else {
                    "Descarga cancelada."
                }
                finishBatch(msg, isError = false, clearInput = false, savedCount = savedTotal)
            } finally {
                activeProcessIds.clear()
                withContext(Dispatchers.IO) {
                    runCatching { batchDir.deleteRecursively() }
                }
                releaseLocks()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun finishBatch(
        message: String,
        isError: Boolean,
        clearInput: Boolean,
        savedCount: Int,
        duplicateCount: Int = 0
    ) {
        _state.value = DownloadState(
            isRunning = false,
            progress = -1,
            statusText = "",
            savedCount = savedCount,
            duplicateCount = duplicateCount,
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
        savedSoFar: AtomicInteger,
        archiveSkipped: AtomicInteger,
        onItemProgress: (pct: Int, phase: String, speed: String) -> Unit
    ): List<File> {
        // Attempt 1: Turbo mode with aria2c (16 parallel connections) if available
        if (RitmoApp.aria2Available) {
            try {
                return executeYtDlp(
                    url = url,
                    workDir = workDir,
                    formatExt = formatExt,
                    formatQuality = formatQuality,
                    includeMetadata = includeMetadata,
                    embedThumbnail = includeMetadata,
                    useAria2c = true,
                    useFallbackClient = false,
                    isPlaylist = isPlaylist,
                    maxItems = maxItems,
                    batchLabel = batchLabel,
                    processId = processId,
                    savedSoFar = savedSoFar,
                    archiveSkipped = archiveSkipped,
                    onItemProgress = onItemProgress
                )
            } catch (ariaErr: Exception) {
                if (isCanceledByUser || ariaErr is CancellationException) {
                    val partial = findCompletedAudioFiles(workDir)
                    if (partial.isNotEmpty()) return partial
                    throw ariaErr
                }
                val partial = findCompletedAudioFiles(workDir)
                if (partial.isNotEmpty() && isPlaylist) return partial
                workDir.listFiles()?.forEach { it.delete() }
            }
        }

        // Attempt 2: Native yt-dlp downloader with chunking + concurrent fragments
        return try {
            executeYtDlp(
                url = url,
                workDir = workDir,
                formatExt = formatExt,
                formatQuality = formatQuality,
                includeMetadata = includeMetadata,
                embedThumbnail = includeMetadata,
                useAria2c = false,
                useFallbackClient = false,
                isPlaylist = isPlaylist,
                maxItems = maxItems,
                batchLabel = batchLabel,
                processId = processId,
                savedSoFar = savedSoFar,
                archiveSkipped = archiveSkipped,
                onItemProgress = onItemProgress
            )
        } catch (nativeErr: Exception) {
            if (isCanceledByUser || nativeErr is CancellationException) {
                val partial = findCompletedAudioFiles(workDir)
                if (partial.isNotEmpty()) return partial
                throw nativeErr
            }
            val partial = findCompletedAudioFiles(workDir)
            if (partial.isNotEmpty() && isPlaylist) return partial

            // Attempt 3: Fallback player_client & without thumbnail (keeps album metadata!)
            if (!isPlaylist) {
                onItemProgress(0, "$batchLabel · Reintentando modo compatible…", "")
                workDir.listFiles()?.forEach { it.delete() }
                executeYtDlp(
                    url = url,
                    workDir = workDir,
                    formatExt = formatExt,
                    formatQuality = formatQuality,
                    includeMetadata = includeMetadata,
                    embedThumbnail = false,
                    useAria2c = false,
                    useFallbackClient = true,
                    isPlaylist = false,
                    maxItems = 1,
                    batchLabel = batchLabel,
                    processId = processId,
                    savedSoFar = savedSoFar,
                    archiveSkipped = archiveSkipped,
                    onItemProgress = onItemProgress
                )
            } else {
                throw nativeErr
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
        useAria2c: Boolean,
        useFallbackClient: Boolean,
        isPlaylist: Boolean,
        maxItems: Int,
        batchLabel: String,
        processId: String,
        @Suppress("UNUSED_PARAMETER") savedSoFar: AtomicInteger,
        archiveSkipped: AtomicInteger,
        onItemProgress: (pct: Int, phase: String, speed: String) -> Unit
    ): List<File> {
        val request = YoutubeDLRequest(url).apply {
            if (isPlaylist) {
                addOption("--yes-playlist")
                addOption("--playlist-end", maxItems.coerceIn(1, MAX_BATCH_SIZE).toString())
                addOption("--ignore-errors")
                addOption("--download-archive", DownloadHistory.getArchiveFile(applicationContext).absolutePath)
                addOption("--no-simulate")
                addCommands(listOf("--print-to-file", "after_move:%(id)s|%(title)s", "${workDir.absolutePath}/meta.txt"))
            } else {
                addOption("--no-playlist")
            }

            // Pick clean audio-only stream directly (never download full video just to extract audio)
            addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")

            // High-speed network flags
            addOption("--concurrent-fragments", "8")
            addOption("--http-chunk-size", "10M")
            addOption("--buffer-size", "16K")
            addOption("--socket-timeout", "15")
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--force-overwrites")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
            addOption("--extractor-retries", "3")
            addOption("--retry-sleep", "exp=1:15")

            if (useAria2c) {
                addOption("--downloader", "http,https,ftp,ftps:libaria2c.so")
                addOption(
                    "--downloader-args",
                    "aria2c:--max-connection-per-server=16 --split=16 --min-split-size=1M --file-allocation=none --max-tries=5 --retry-wait=2 --console-log-level=warn --summary-interval=1"
                )
            }

            if (useFallbackClient) {
                addOption("--extractor-args", "youtube:player_client=android_vr,ios,mweb")
            }

            addOption("--extract-audio")
            addOption("--audio-format", formatExt)
            addOption("--audio-quality", formatQuality)

            if (includeMetadata) {
                addOption("--embed-metadata")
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
        var currentTrackMaxPct = 0
        var lastSpeed = ""
        archiveSkipped.set(0)

        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            if (line.contains("has already been recorded in the archive", ignoreCase = true)) {
                archiveSkipped.incrementAndGet()
            }
            val match = PLAYLIST_ITEM_REGEX.find(line)
            if (match != null) {
                val parsedItem = match.groupValues[1].toIntOrNull() ?: currentPlaylistItem
                val parsedTotal = match.groupValues[2].toIntOrNull() ?: totalPlaylistItems
                if (parsedItem > currentPlaylistItem) {
                    currentPlaylistItem = parsedItem
                    currentTrackMaxPct = 0
                    lastSpeed = ""
                }
                if (parsedTotal > 0) {
                    totalPlaylistItems = parsedTotal
                }
            }

            val ytdlpSpeed = YTDLP_SPEED_REGEX.find(line)?.groupValues?.get(1)
            val ariaSpeed = ARIA_DL_REGEX.find(line)?.groupValues?.get(1)?.let { "$it/s" }
            if (ytdlpSpeed != null) {
                lastSpeed = ytdlpSpeed.replace(" ", "")
            } else if (ariaSpeed != null) {
                lastSpeed = ariaSpeed.replace(" ", "")
            }

            val ariaPct = ARIA_PCT_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
            val ariaEta = ARIA_ETA_REGEX.find(line)?.groupValues?.get(1)

            val rawPct = when {
                progress >= 0f -> progress.toInt().coerceIn(0, 100)
                ariaPct != null -> ariaPct.coerceIn(0, 100)
                else -> -1
            }
            if (rawPct > currentTrackMaxPct) {
                currentTrackMaxPct = rawPct
            }

            val itemOverallPct = if (isPlaylist && totalPlaylistItems > 0) {
                val itemIdx = (currentPlaylistItem - 1).coerceAtLeast(0)
                ((itemIdx * 100 + currentTrackMaxPct) / totalPlaylistItems).coerceIn(0, 96)
            } else {
                currentTrackMaxPct.coerceIn(0, 96)
            }

            val prefix = if (isPlaylist && totalPlaylistItems > 0) {
                "Playlist $currentPlaylistItem/$totalPlaylistItems"
            } else {
                batchLabel
            }

            val speedPart = if (lastSpeed.isNotEmpty()) " · $lastSpeed" else ""
            val etaPart = when {
                etaInSeconds > 0 -> " · ~${etaInSeconds}s"
                !ariaEta.isNullOrBlank() -> " · ~$ariaEta"
                else -> ""
            }

            when {
                rawPct >= 0 -> {
                    onItemProgress(
                        itemOverallPct,
                        "$prefix · $itemOverallPct%$speedPart$etaPart",
                        lastSpeed
                    )
                }
                line.contains("ExtractAudio", ignoreCase = true) || line.contains("ffmpeg", ignoreCase = true) -> {
                    val verb = if (formatExt == "m4a") "Empaquetando M4A…" else "Convirtiendo a ${formatExt.uppercase()}…"
                    val phasePct = if (isPlaylist && totalPlaylistItems > 0) {
                        val itemIdx = (currentPlaylistItem - 1).coerceAtLeast(0)
                        ((itemIdx * 100 + 92) / totalPlaylistItems).coerceIn(0, 96)
                    } else {
                        itemOverallPct.coerceAtLeast(92)
                    }
                    onItemProgress(phasePct, "$prefix · $verb", lastSpeed)
                }
                line.contains("EmbedThumbnail", ignoreCase = true) -> {
                    val phasePct = if (isPlaylist && totalPlaylistItems > 0) {
                        val itemIdx = (currentPlaylistItem - 1).coerceAtLeast(0)
                        ((itemIdx * 100 + 95) / totalPlaylistItems).coerceIn(0, 96)
                    } else {
                        itemOverallPct.coerceAtLeast(95)
                    }
                    onItemProgress(phasePct, "$prefix · Incrustando carátula…", lastSpeed)
                }
                match != null -> {
                    onItemProgress(itemOverallPct, "$prefix · Preparando…", lastSpeed)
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
        val ids = activeProcessIds.toList()
        activeProcessIds.clear()
        for (pid in ids) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
        downloadJob?.cancel()
    }

    private fun syncPlaylistMetaFile(workDir: File) {
        val metaFile = File(workDir, "meta.txt")
        if (!metaFile.exists()) return
        runCatching {
            metaFile.readLines().forEach { line ->
                val parts = line.split("|", limit = 2)
                if (parts.size == 2) {
                    val ytId = parts[0].trim()
                    val title = parts[1].trim()
                    if (ytId.isNotEmpty()) {
                        DownloadHistory.recordYoutubeArchiveId(applicationContext, ytId, title)
                    }
                }
            }
        }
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
            .setColor(0xFF00E5FF.toInt())
            .setContentTitle("⚡ Ritmo · Descargando audio")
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

        val title = if (isError) "Ritmo · Error en la descarga" else "✨ Ritmo · Descarga completada"
        val notification = NotificationCompat.Builder(this, CHANNEL_DONE_ID)
            .setSmallIcon(R.drawable.ic_music_note)
            .setColor(if (isError) 0xFFEC4899.toInt() else 0xFF00E5FF.toInt())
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
                description = "Muestra el progreso y velocidad mientras Ritmo descarga música."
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

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ritmo:DownloadWakeLock").apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(wifiMode, "Ritmo:DownloadWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        wakeLock?.let {
            if (it.isHeld) runCatching { it.release() }
        }
        wakeLock = null
        wifiLock?.let {
            if (it.isHeld) runCatching { it.release() }
        }
        wifiLock = null
    }
}
