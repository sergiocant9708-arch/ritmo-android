package com.ritmo.musicdownloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.ritmo.musicdownloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {

    companion object {
        const val MAX_BATCH_SIZE = 30
        private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "opus", "ogg", "flac", "webm", "aac")
        private val URL_REGEX = Regex("""https?://[^\s<>"]+""")
        private val PLAYLIST_ITEM_REGEX = Regex("""Downloading item (\d+) of (\d+)""", RegexOption.IGNORE_CASE)
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TrackAdapter

    private var downloadJob: Job? = null
    private var activeProcessId: String? = null
    private var isUpdatingEngine = false
    private var isCanceledByUser = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshTrackList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerView()
        setupActions()
        requestNeededPermissions()
        handleShareIntent(intent)
        refreshTrackList()
        updateLinkCounter()

        // Pre-warm yt-dlp + ffmpeg in the background so the first download starts faster
        lifecycleScope.launch {
            try {
                RitmoApp.ensureEngineReady(applicationContext)
            } catch (_: Exception) {
                // Error will be surfaced clearly if user attempts a download
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshTrackList()
    }

    private fun setupRecyclerView() {
        adapter = TrackAdapter { track -> playTrack(track) }
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = adapter
    }

    private fun setupActions() {
        binding.etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateLinkCounter()
            }
        })
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnClear.setOnClickListener {
            binding.etUrl.setText("")
            hideBanner()
        }
        binding.btnDownload.setOnClickListener { startDownloadFlow() }
        binding.btnCancel.setOnClickListener { cancelActiveDownload() }
        binding.btnUpdateEngine.setOnClickListener { updateEngine() }
        binding.switchPlaylist.setOnCheckedChangeListener { _, _ -> updateLinkCounter() }
    }

    private fun updateLinkCounter() {
        val urls = extractUrls(binding.etUrl.text?.toString().orEmpty())
        val count = urls.size
        val displayCount = count.coerceAtMost(MAX_BATCH_SIZE)
        binding.tvLinkCount.text = "$displayCount / $MAX_BATCH_SIZE"
        val colorRes = when {
            count > MAX_BATCH_SIZE -> R.color.warning_amber
            count > 0 -> R.color.accent
            else -> R.color.text_muted
        }
        binding.tvLinkCount.setTextColor(ContextCompat.getColor(this, colorRes))

        val isPlaylistLink = urls.any { isExplicitPlaylistUrl(it) } ||
            (binding.switchPlaylist.isChecked && urls.any { it.contains("list=", ignoreCase = true) })

        binding.btnDownload.text = when {
            count > 1 -> "Descargar $displayCount canciones"
            isPlaylistLink -> "Descargar playlist (máx. $MAX_BATCH_SIZE)"
            else -> getString(R.string.btn_download)
        }
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val incoming = extractUrls(shared)
            if (incoming.isEmpty()) {
                appendOrSetText(shared.trim())
                showBanner("Enlace recibido. Pulsa «Descargar música» para guardarla.", isError = false)
                return
            }
            val added = mergeUrlsIntoInput(incoming)
            if (incoming.any { isExplicitPlaylistUrl(it) }) {
                binding.switchPlaylist.isChecked = true
                updateLinkCounter()
                showBanner("Playlist recibida: se descargarán hasta $MAX_BATCH_SIZE canciones.", isError = false)
            } else if (added > 0) {
                val total = extractUrls(binding.etUrl.text?.toString().orEmpty()).size.coerceAtMost(MAX_BATCH_SIZE)
                showBanner("Enlace agregado a la lista ($total / $MAX_BATCH_SIZE).", isError = false)
            } else {
                showBanner("Ese enlace ya estaba en tu lista o llegaste al máximo de $MAX_BATCH_SIZE por lote.", isError = false)
            }
        }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "El portapapeles está vacío", Toast.LENGTH_SHORT).show()
            return
        }

        val incoming = extractUrls(text)
        if (incoming.isEmpty()) {
            appendOrSetText(text.trim())
            hideBanner()
            return
        }

        val added = mergeUrlsIntoInput(incoming)
        if (incoming.any { isExplicitPlaylistUrl(it) }) {
            binding.switchPlaylist.isChecked = true
            updateLinkCounter()
            showBanner("Playlist detectada: se descargarán hasta $MAX_BATCH_SIZE canciones.", isError = false)
        } else if (added == 0) {
            Toast.makeText(this, "El enlace ya está en la lista o se alcanzó $MAX_BATCH_SIZE", Toast.LENGTH_SHORT).show()
        } else {
            hideBanner()
        }
    }

    private fun appendOrSetText(value: String) {
        val current = binding.etUrl.text?.toString().orEmpty().trim()
        val updated = if (current.isEmpty()) value else "$current\n$value"
        binding.etUrl.setText(updated)
        binding.etUrl.setSelection(updated.length)
    }

    private fun mergeUrlsIntoInput(incoming: List<String>): Int {
        val existing = extractUrls(binding.etUrl.text?.toString().orEmpty()).toMutableList()
        var added = 0
        for (url in incoming) {
            if (existing.size >= MAX_BATCH_SIZE) break
            if (!existing.contains(url)) {
                existing.add(url)
                added++
            }
        }
        val joined = existing.joinToString("\n")
        binding.etUrl.setText(joined)
        binding.etUrl.setSelection(joined.length)
        return added
    }

    private fun startDownloadFlow() {
        if (downloadJob?.isActive == true || isUpdatingEngine) return

        val allUrls = extractUrls(binding.etUrl.text?.toString().orEmpty())
        if (allUrls.isEmpty()) {
            showBanner("Pega 1 o hasta $MAX_BATCH_SIZE enlaces válidos de YouTube o YouTube Music (https://…).", isError = true)
            return
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNeededPermissions()
            showBanner("Concede el permiso de almacenamiento y vuelve a intentar.", isError = true)
            return
        }

        val urlsToProcess = allUrls.take(MAX_BATCH_SIZE)
        val truncatedCount = (allUrls.size - urlsToProcess.size).coerceAtLeast(0)

        val formatChoice = when (binding.chipGroupFormat.checkedChipId) {
            R.id.chipMp3Mid -> AudioFormatOption("mp3", "192K", "MP3 192 kbps")
            R.id.chipM4a -> AudioFormatOption("m4a", "0", "M4A original")
            else -> AudioFormatOption("mp3", "320K", "MP3 320 kbps")
        }
        val includeMetadata = binding.switchMetadata.isChecked
        val playlistSwitchOn = binding.switchPlaylist.isChecked

        isCanceledByUser = false
        setBusyState(true)
        hideBanner()
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Preparando motor de audio…"

        downloadJob = lifecycleScope.launch {
            val batchDir = File(getExternalFilesDir(null), "work/${UUID.randomUUID()}")
            var totalSaved = 0
            var failedUrls = 0
            var lastErrorMsg = ""
            var lastSavedTitle = ""

            try {
                RitmoApp.ensureEngineReady(applicationContext)
                if (!batchDir.exists()) batchDir.mkdirs()

                for ((index, url) in urlsToProcess.withIndex()) {
                    if (isCanceledByUser || totalSaved >= MAX_BATCH_SIZE) break

                    val remainingQuota = MAX_BATCH_SIZE - totalSaved
                    val isPlaylist = isExplicitPlaylistUrl(url) ||
                        (playlistSwitchOn && url.contains("list=", ignoreCase = true))

                    val itemDir = File(batchDir, "item-$index")
                    if (!itemDir.exists()) itemDir.mkdirs()

                    val batchLabel = if (urlsToProcess.size > 1) {
                        "Canción ${index + 1} de ${urlsToProcess.size}"
                    } else if (isPlaylist) {
                        "Playlist (máx. $remainingQuota)"
                    } else {
                        "Obteniendo audio"
                    }

                    withContext(Dispatchers.Main) {
                        binding.progressBar.isIndeterminate = true
                        binding.tvStatus.text = "$batchLabel · ${formatChoice.label}…"
                    }

                    val processId = "ritmo-${UUID.randomUUID()}"
                    activeProcessId = processId

                    try {
                        val producedFiles = withContext(Dispatchers.IO) {
                            runYtDlpWithFallback(
                                url = url,
                                workDir = itemDir,
                                format = formatChoice,
                                includeMetadata = includeMetadata,
                                isPlaylist = isPlaylist,
                                maxItems = remainingQuota,
                                batchLabel = batchLabel,
                                processId = processId
                            )
                        }

                        if (producedFiles.isEmpty()) {
                            failedUrls++
                            lastErrorMsg = "No se generó audio."
                        } else {
                            withContext(Dispatchers.Main) {
                                binding.progressBar.isIndeterminate = true
                                binding.tvStatus.text = "Guardando ${producedFiles.size} archivo(s) en Música/Ritmo…"
                            }
                            for (file in producedFiles) {
                                if (totalSaved >= MAX_BATCH_SIZE) break
                                val saved = withContext(Dispatchers.IO) {
                                    MediaPublisher.publishAudio(applicationContext, file)
                                }
                                totalSaved++
                                lastSavedTitle = saved.title
                            }
                            refreshTrackList()
                        }
                    } catch (ce: CancellationException) {
                        // Save any completed playlist files even if user canceled mid-way
                        val partialSaved = publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved)
                        totalSaved += partialSaved
                        throw ce
                    } catch (e: Exception) {
                        // Save any completed playlist files before moving on
                        val partialSaved = publishCompletedFilesQuietly(itemDir, MAX_BATCH_SIZE - totalSaved)
                        totalSaved += partialSaved
                        if (isCanceledByUser) break
                        if (partialSaved == 0) {
                            failedUrls++
                            lastErrorMsg = e.message.orEmpty()
                        }
                        refreshTrackList()
                    } finally {
                        activeProcessId = null
                        withContext(Dispatchers.IO) {
                            runCatching { itemDir.deleteRecursively() }
                        }
                    }
                }

                when {
                    isCanceledByUser -> {
                        val msg = if (totalSaved > 0) {
                            "Descarga cancelada. Se guardaron $totalSaved canción(es) en Música/Ritmo."
                        } else {
                            "Descarga cancelada."
                        }
                        showBanner(msg, isError = false)
                    }
                    totalSaved > 0 -> {
                        val extraError = if (failedUrls > 0) " ($failedUrls enlace(s) con error)" else ""
                        val extraTrim = if (truncatedCount > 0) " · Se procesaron los primeros $MAX_BATCH_SIZE." else ""
                        val msg = if (totalSaved == 1 && urlsToProcess.size == 1 && failedUrls == 0) {
                            "¡Listo! Guardada: $lastSavedTitle"
                        } else {
                            "¡Listo! $totalSaved canción(es) guardada(s) en Música/Ritmo$extraError$extraTrim"
                        }
                        showBanner(msg, isError = false)
                        if (failedUrls == 0) {
                            binding.etUrl.setText("")
                        }
                    }
                    else -> {
                        val friendly = formatFriendlyError(lastErrorMsg)
                        showBanner(friendly, isError = true)
                    }
                }
            } catch (_: CancellationException) {
                val msg = if (totalSaved > 0) {
                    "Descarga cancelada. Se guardaron $totalSaved canción(es) en Música/Ritmo."
                } else {
                    "Descarga cancelada."
                }
                showBanner(msg, isError = false)
            } finally {
                activeProcessId = null
                refreshTrackList()
                withContext(Dispatchers.IO) {
                    runCatching { batchDir.deleteRecursively() }
                }
                setBusyState(false)
                updateLinkCounter()
            }
        }
    }

    private fun runYtDlpWithFallback(
        url: String,
        workDir: File,
        format: AudioFormatOption,
        includeMetadata: Boolean,
        isPlaylist: Boolean,
        maxItems: Int,
        batchLabel: String,
        processId: String
    ): List<File> {
        return try {
            executeYtDlp(
                url = url,
                workDir = workDir,
                format = format,
                includeMetadata = includeMetadata,
                embedThumbnail = includeMetadata,
                isPlaylist = isPlaylist,
                maxItems = maxItems,
                batchLabel = batchLabel,
                processId = processId
            )
        } catch (firstErr: Exception) {
            if (!isPlaylist && includeMetadata && !isCanceledByUser && firstErr !is CancellationException) {
                val existing = findCompletedAudioFiles(workDir)
                if (existing.isNotEmpty()) return existing
                runOnUiThread {
                    binding.tvStatus.text = "$batchLabel · Reintentando sin carátula…"
                }
                workDir.listFiles()?.forEach { it.delete() }
                executeYtDlp(
                    url = url,
                    workDir = workDir,
                    format = format,
                    includeMetadata = true,
                    embedThumbnail = false,
                    isPlaylist = false,
                    maxItems = 1,
                    batchLabel = batchLabel,
                    processId = processId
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
        format: AudioFormatOption,
        includeMetadata: Boolean,
        embedThumbnail: Boolean,
        isPlaylist: Boolean,
        maxItems: Int,
        batchLabel: String,
        processId: String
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
            addOption("--audio-format", format.ext)
            addOption("--audio-quality", format.quality)
            if (includeMetadata) {
                addOption("--embed-metadata")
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

            runOnUiThread {
                val prefix = if (isPlaylist && totalPlaylistItems > 0) {
                    "Playlist $currentPlaylistItem/$totalPlaylistItems"
                } else {
                    batchLabel
                }

                when {
                    progress >= 0f -> {
                        binding.progressBar.isIndeterminate = false
                        binding.progressBar.progress = progress.toInt().coerceIn(0, 100)
                        val etaText = if (etaInSeconds > 0) " · ~${etaInSeconds}s" else ""
                        binding.tvStatus.text = "$prefix · ${progress.toInt()}%$etaText"
                    }
                    line.contains("ExtractAudio", ignoreCase = true) || line.contains("ffmpeg", ignoreCase = true) -> {
                        binding.progressBar.isIndeterminate = true
                        binding.tvStatus.text = "$prefix · Convirtiendo a ${format.ext.uppercase()}…"
                    }
                    line.contains("EmbedThumbnail", ignoreCase = true) -> {
                        binding.progressBar.isIndeterminate = true
                        binding.tvStatus.text = "$prefix · Incrustando carátula…"
                    }
                    match != null -> {
                        binding.progressBar.isIndeterminate = true
                        binding.tvStatus.text = "$prefix · Preparando…"
                    }
                }
            }
        }

        return findCompletedAudioFiles(workDir)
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

    private fun cancelActiveDownload() {
        isCanceledByUser = true
        val pid = activeProcessId
        activeProcessId = null
        if (pid != null) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
        }
        downloadJob?.cancel()
    }

    private fun updateEngine() {
        if (downloadJob?.isActive == true || isUpdatingEngine) {
            Toast.makeText(this, "Espera a que termine el proceso actual", Toast.LENGTH_SHORT).show()
            return
        }

        isUpdatingEngine = true
        binding.btnUpdateEngine.isEnabled = false
        binding.btnDownload.isEnabled = false
        binding.progressContainer.visibility = View.VISIBLE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Buscando actualización de yt-dlp…"
        hideBanner()

        lifecycleScope.launch {
            try {
                RitmoApp.ensureEngineReady(applicationContext)
                val status = withContext(Dispatchers.IO) {
                    YoutubeDL.getInstance().updateYoutubeDL(
                        applicationContext,
                        YoutubeDL.UpdateChannel.STABLE
                    )
                }
                val text = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "Motor yt-dlp actualizado correctamente."
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "El motor yt-dlp ya está al día."
                    else -> "Estado de actualización: $status"
                }
                showBanner(text, isError = false)
            } catch (e: Exception) {
                showBanner("No se pudo actualizar yt-dlp: ${e.message?.take(120)}", isError = true)
            } finally {
                isUpdatingEngine = false
                binding.progressContainer.visibility = View.GONE
                binding.btnUpdateEngine.isEnabled = true
                binding.btnDownload.isEnabled = true
            }
        }
    }

    private fun refreshTrackList() {
        lifecycleScope.launch {
            val tracks = withContext(Dispatchers.IO) {
                MediaPublisher.listTracks(applicationContext)
            }
            adapter.submitList(tracks)
            binding.tvTrackCount.text = tracks.size.toString()
            binding.tvEmptyTracks.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE
            binding.rvTracks.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun playTrack(track: SavedTrack) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(track.uri, track.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Reproducir con"))
        } catch (_: Exception) {
            Toast.makeText(this, "No se encontró un reproductor de música.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setBusyState(busy: Boolean) {
        binding.btnDownload.isEnabled = !busy
        binding.btnUpdateEngine.isEnabled = !busy
        binding.btnPaste.isEnabled = !busy
        binding.btnClear.isEnabled = !busy
        binding.switchPlaylist.isEnabled = !busy
        binding.switchMetadata.isEnabled = !busy
        binding.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        binding.progressContainer.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun showBanner(message: String, isError: Boolean) {
        binding.tvBanner.visibility = View.VISIBLE
        binding.tvBanner.text = message
        binding.tvBanner.setBackgroundColor(
            ContextCompat.getColor(this, if (isError) R.color.error_bg else R.color.accent_soft)
        )
        binding.tvBanner.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error_red else R.color.accent)
        )
    }

    private fun hideBanner() {
        binding.tvBanner.visibility = View.GONE
    }

    private fun extractUrls(text: String): List<String> {
        return URL_REGEX.findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ')') }
            .distinct()
            .toList()
    }

    private fun isExplicitPlaylistUrl(url: String): Boolean {
        return url.contains("/playlist?", ignoreCase = true) ||
            (url.contains("list=", ignoreCase = true) && !url.contains("watch?", ignoreCase = true) && !url.contains("youtu.be/", ignoreCase = true))
    }

    private data class AudioFormatOption(
        val ext: String,
        val quality: String,
        val label: String
    )
}
