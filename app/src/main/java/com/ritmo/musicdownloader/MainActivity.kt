package com.ritmo.musicdownloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TrackAdapter

    private var downloadJob: Job? = null
    private var activeProcessId: String? = null
    private var isUpdatingEngine = false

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
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnClear.setOnClickListener {
            binding.etUrl.setText("")
            hideBanner()
        }
        binding.btnDownload.setOnClickListener { startDownloadFlow() }
        binding.btnCancel.setOnClickListener { cancelActiveDownload() }
        binding.btnUpdateEngine.setOnClickListener { updateEngine() }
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
            val extracted = extractUrl(shared) ?: shared.trim()
            binding.etUrl.setText(extracted)
            binding.etUrl.setSelection(extracted.length)
            showBanner("Enlace recibido. Pulsa «Descargar música» para guardarla.", isError = false)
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
        val url = extractUrl(text) ?: text.trim()
        binding.etUrl.setText(url)
        binding.etUrl.setSelection(url.length)
        hideBanner()
    }

    private fun startDownloadFlow() {
        if (downloadJob?.isActive == true || isUpdatingEngine) return

        val rawInput = binding.etUrl.text?.toString().orEmpty()
        val url = extractUrl(rawInput)
        if (url == null) {
            showBanner("Pega un enlace válido de YouTube o YouTube Music (https://…).", isError = true)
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

        val formatChoice = when (binding.chipGroupFormat.checkedChipId) {
            R.id.chipMp3Mid -> AudioFormatOption("mp3", "192K", "MP3 192 kbps")
            R.id.chipM4a -> AudioFormatOption("m4a", "0", "M4A original")
            else -> AudioFormatOption("mp3", "320K", "MP3 320 kbps")
        }
        val includeMetadata = binding.switchMetadata.isChecked

        setBusyState(true)
        hideBanner()
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Preparando motor de audio…"

        val processId = "ritmo-${UUID.randomUUID()}"
        activeProcessId = processId

        downloadJob = lifecycleScope.launch {
            val workDir = File(getExternalFilesDir(null), "work/${UUID.randomUUID()}")
            try {
                RitmoApp.ensureEngineReady(applicationContext)

                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Obteniendo canción en ${formatChoice.label}…"
                }

                if (!workDir.exists()) workDir.mkdirs()

                val outputFile = withContext(Dispatchers.IO) {
                    try {
                        executeYtDlp(
                            url = url,
                            workDir = workDir,
                            format = formatChoice,
                            includeMetadata = includeMetadata,
                            embedThumbnail = includeMetadata,
                            processId = processId
                        )
                    } catch (firstErr: Exception) {
                        if (includeMetadata && activeProcessId != null && firstErr !is CancellationException) {
                            withContext(Dispatchers.Main) {
                                binding.tvStatus.text = "Reintentando sin carátula incrustada…"
                            }
                            workDir.listFiles()?.forEach { it.delete() }
                            executeYtDlp(
                                url = url,
                                workDir = workDir,
                                format = formatChoice,
                                includeMetadata = true,
                                embedThumbnail = false,
                                processId = processId
                            )
                        } else {
                            throw firstErr
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    binding.progressBar.isIndeterminate = true
                    binding.tvStatus.text = "Guardando en Música/Ritmo…"
                }

                val saved = withContext(Dispatchers.IO) {
                    MediaPublisher.publishAudio(applicationContext, outputFile)
                }

                showBanner("¡Listo! Guardada: ${saved.title}", isError = false)
                refreshTrackList()
                binding.etUrl.setText("")
            } catch (_: CancellationException) {
                showBanner("Descarga cancelada.", isError = false)
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (activeProcessId == null || msg.contains("Canceled", ignoreCase = true) || msg.contains("interrupted", ignoreCase = true)) {
                    showBanner("Descarga cancelada.", isError = false)
                } else {
                    val friendly = when {
                        msg.contains("Unable to resolve host", true) || msg.contains("Network", true) ->
                            "Sin conexión a internet. Verifica tu red."
                        msg.contains("Private video", true) ->
                            "Este video es privado y no se puede descargar."
                        msg.contains("Sign in to confirm", true) ->
                            "YouTube pidió verificación. Prueba «Actualizar» arriba o intenta con otro enlace."
                        else -> "No se pudo descargar. Prueba pulsar «Actualizar» arriba.\nDetalle: ${msg.take(180)}"
                    }
                    showBanner(friendly, isError = true)
                }
            } finally {
                activeProcessId = null
                withContext(Dispatchers.IO) {
                    runCatching { workDir.deleteRecursively() }
                }
                setBusyState(false)
            }
        }
    }

    private fun executeYtDlp(
        url: String,
        workDir: File,
        format: AudioFormatOption,
        includeMetadata: Boolean,
        embedThumbnail: Boolean,
        processId: String
    ): File {
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--continue")
            addOption("--force-overwrites")
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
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

        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
            runOnUiThread {
                if (progress >= 0f) {
                    binding.progressBar.isIndeterminate = false
                    binding.progressBar.progress = progress.toInt().coerceIn(0, 100)
                    val etaText = if (etaInSeconds > 0) " · ~${etaInSeconds}s" else ""
                    binding.tvStatus.text = "Descargando ${progress.toInt()}%$etaText"
                } else if (line.contains("ExtractAudio", ignoreCase = true) || line.contains("ffmpeg", ignoreCase = true)) {
                    binding.progressBar.isIndeterminate = true
                    binding.tvStatus.text = "Convirtiendo audio a ${format.ext.uppercase()}…"
                } else if (line.contains("EmbedThumbnail", ignoreCase = true)) {
                    binding.progressBar.isIndeterminate = true
                    binding.tvStatus.text = "Incrustando carátula…"
                }
            }
        }

        val audioExtensions = setOf("mp3", "m4a", "opus", "ogg", "flac", "webm", "aac")
        val produced = workDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in audioExtensions }
            ?.maxByOrNull { it.lastModified() }
            ?: throw IllegalStateException("No se generó el archivo de audio.")

        return produced
    }

    private fun cancelActiveDownload() {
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

    private fun extractUrl(text: String): String? {
        val matcher = Regex("""https?://[^\s<>"]+""").find(text)
        return matcher?.value?.trimEnd('.', ',', ';', ')')
    }

    private data class AudioFormatOption(
        val ext: String,
        val quality: String,
        val label: String
    )
}
