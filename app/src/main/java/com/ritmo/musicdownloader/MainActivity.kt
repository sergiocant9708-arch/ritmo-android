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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.ritmo.musicdownloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MAX_BATCH_SIZE = DownloadService.MAX_BATCH_SIZE
        private val URL_REGEX = Regex("""https?://[^\s<>"]+""")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TrackAdapter

    private var isUpdatingEngine = false
    private var lastHandledFinishId = 0L
    private var lastObservedSavedCount = 0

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
        observeDownloadService()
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

    private fun observeDownloadService() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadService.state.collect { st ->
                    if (isUpdatingEngine) return@collect

                    setBusyState(st.isRunning)
                    if (st.isRunning) {
                        if (st.progress >= 0) {
                            binding.progressBar.isIndeterminate = false
                            binding.progressBar.progress = st.progress.coerceIn(0, 100)
                        } else {
                            binding.progressBar.isIndeterminate = true
                        }
                        if (st.statusText.isNotEmpty()) {
                            binding.tvStatus.text = st.statusText
                        }
                    }

                    if (st.savedCount > lastObservedSavedCount) {
                        lastObservedSavedCount = st.savedCount
                        refreshTrackList()
                    } else if (st.savedCount == 0 && st.isRunning) {
                        lastObservedSavedCount = 0
                    }

                    if (st.finishEventId != 0L && st.finishEventId != lastHandledFinishId && !st.isRunning) {
                        lastHandledFinishId = st.finishEventId
                        st.finishMessage?.let { msg ->
                            showBanner(msg, isError = st.finishIsError)
                        }
                        if (st.clearInputOnSuccess) {
                            binding.etUrl.setText("")
                        }
                        refreshTrackList()
                        updateLinkCounter()
                    }
                }
            }
        }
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

        val isPlaylistLink = urls.any { DownloadService.isExplicitPlaylistUrl(it) } ||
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
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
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
            if (incoming.any { DownloadService.isExplicitPlaylistUrl(it) }) {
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
        if (incoming.any { DownloadService.isExplicitPlaylistUrl(it) }) {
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
        if (DownloadService.state.value.isRunning || isUpdatingEngine) return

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

        val urlsToProcess = ArrayList(allUrls.take(MAX_BATCH_SIZE))
        val truncatedCount = (allUrls.size - urlsToProcess.size).coerceAtLeast(0)

        val (formatExt, formatQuality, formatLabel) = when (binding.chipGroupFormat.checkedChipId) {
            R.id.chipMp3Mid -> Triple("mp3", "192K", "MP3 192 kbps")
            R.id.chipM4a -> Triple("m4a", "0", "M4A original")
            else -> Triple("mp3", "320K", "MP3 320 kbps")
        }

        hideBanner()
        lastObservedSavedCount = 0
        setBusyState(true)
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Iniciando descarga en segundo plano…"

        val startIntent = DownloadService.createStartIntent(
            context = this,
            urls = urlsToProcess,
            formatExt = formatExt,
            formatQuality = formatQuality,
            formatLabel = formatLabel,
            includeMetadata = binding.switchMetadata.isChecked,
            playlistSwitchOn = binding.switchPlaylist.isChecked,
            truncatedCount = truncatedCount
        )
        ContextCompat.startForegroundService(this, startIntent)
    }

    private fun cancelActiveDownload() {
        if (!DownloadService.state.value.isRunning) return
        binding.tvStatus.text = "Cancelando descarga…"
        startService(DownloadService.createCancelIntent(this))
    }

    private fun updateEngine() {
        if (DownloadService.state.value.isRunning || isUpdatingEngine) {
            Toast.makeText(this, "Espera a que termine la descarga actual", Toast.LENGTH_SHORT).show()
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
}
