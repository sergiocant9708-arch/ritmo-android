package com.ritmo.musicdownloader

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ritmo.musicdownloader.databinding.ActivityMainBinding
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MAX_BATCH_SIZE = DownloadService.MAX_BATCH_SIZE
        private const val AUTO_DOWNLOAD_DEBOUNCE_MS = 850L
        private val URL_REGEX = Regex("""https?://[^\s<>"]+""")
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: TrackAdapter

    private var allTracks: List<SavedTrack> = emptyList()
    private var pendingRepairTracks: List<SavedTrack> = emptyList()
    private var pendingDeleteTrack: SavedTrack? = null
    private val pendingQueueUrls = mutableListOf<String>()

    private val autoDownloadHandler = Handler(Looper.getMainLooper())
    private val autoDownloadRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            val urls = extractUrls(binding.etUrl.text?.toString().orEmpty())
            val sig = urls.joinToString("\n")
            if (urls.isNotEmpty() && sig != lastAutoSignature) {
                lastAutoSignature = sig
                startDownloadFlow(fromAutoTrigger = true)
            }
        }
    }
    private var isProgrammaticTextChange = false
    private var lastAutoSignature = ""

    private var isUpdatingEngine = false
    private var isRepairing = false
    private var lastHandledFinishId = 0L
    private var lastObservedSavedCount = 0
    private var livePulseAnimator: ObjectAnimator? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshTrackList()
    }

    private val writeRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val pending = pendingRepairTracks
        pendingRepairTracks = emptyList()
        if (result.resultCode == Activity.RESULT_OK && pending.isNotEmpty()) {
            executeRepairBatch(pending, allowPermissionPrompt = false)
        } else {
            setRepairBusy(false)
            showLibraryBanner("No se concedió permiso para modificar las canciones anteriores.", isError = true)
        }
    }

    private val deleteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val deletedTrack = pendingDeleteTrack
        pendingDeleteTrack = null
        if (result.resultCode == Activity.RESULT_OK) {
            if (deletedTrack != null) {
                DownloadHistory.removeByTitle(applicationContext, deletedTrack.title)
            }
            adapter.clearCache()
            refreshTrackList()
            showLibraryBanner("Canción eliminada.", isError = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerView()
        setupBottomNav()
        setupFxToggle()
        setupActions()
        observeDownloadService()
        requestNeededPermissions()
        handleShareIntent(intent)
        refreshTrackList()
        updateLinkCounter()

        // Smooth futuristic entrance reveal
        binding.downloadContent.alpha = 0f
        binding.downloadContent.translationY = 18f * resources.displayMetrics.density
        binding.downloadContent.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(420L)
            .setInterpolator(DecelerateInterpolator(2.2f))
            .start()

        // Pre-warm yt-dlp + ffmpeg + aria2c and refresh yt-dlp once per day
        lifecycleScope.launch {
            try {
                RitmoApp.ensureEngineReady(applicationContext)
                RitmoApp.autoUpdateYtDlpIfStale(applicationContext)
            } catch (_: Exception) {
                // Error will be surfaced clearly if user attempts a download or repair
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
        adapter = TrackAdapter(
            onPlayClick = { track -> playTrack(track) },
            onShareClick = { track -> shareTrack(track) },
            onDeleteClick = { track -> confirmDeleteTrack(track) }
        )
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = adapter
    }

    private fun setupBottomNav() {
        binding.bottomNav.selectedItemId = R.id.nav_download
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_download -> {
                    switchTabPage(show = binding.pageDownload, hide = binding.pageLibrary)
                    true
                }
                R.id.nav_library -> {
                    switchTabPage(show = binding.pageLibrary, hide = binding.pageDownload)
                    refreshTrackList()
                    true
                }
                else -> false
            }
        }
    }

    private fun switchTabPage(show: View, hide: View) {
        if (show.visibility == View.VISIBLE) return
        hide.visibility = View.GONE
        show.alpha = 0f
        show.translationY = 12f * resources.displayMetrics.density
        show.visibility = View.VISIBLE
        show.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator(2f))
            .start()
    }

    private fun setupFxToggle() {
        val prefs = getSharedPreferences("ritmo_prefs", Context.MODE_PRIVATE)
        var fxOn = prefs.getBoolean("cyber_fx_enabled", true)
        binding.cyberAtmosphere.setFxEnabled(fxOn)
        binding.btnToggleFx.alpha = if (fxOn) 1f else 0.42f

        binding.btnToggleFx.setOnClickListener {
            fxOn = !fxOn
            prefs.edit().putBoolean("cyber_fx_enabled", fxOn).apply()
            binding.cyberAtmosphere.setFxEnabled(fxOn)
            binding.btnToggleFx.alpha = if (fxOn) 1f else 0.42f
            Toast.makeText(
                this,
                if (fxOn) "✨ Efectos Cyber activados" else "Efectos Cyber desactivados",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onDestroy() {
        autoDownloadHandler.removeCallbacks(autoDownloadRunnable)
        livePulseAnimator?.cancel()
        livePulseAnimator = null
        super.onDestroy()
    }

    private fun setupActions() {
        binding.etUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateLinkCounter()
                if (isProgrammaticTextChange) return
                autoDownloadHandler.removeCallbacks(autoDownloadRunnable)
                val urls = extractUrls(s?.toString().orEmpty())
                if (urls.isEmpty()) {
                    lastAutoSignature = ""
                } else {
                    autoDownloadHandler.postDelayed(autoDownloadRunnable, AUTO_DOWNLOAD_DEBOUNCE_MS)
                }
            }
        })

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val hasText = !s.isNullOrBlank()
                binding.btnClearSearch.visibility = if (hasText) View.VISIBLE else View.GONE
                applySearchFilter()
            }
        })

        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.setText("")
        }
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnClear.setOnClickListener {
            autoDownloadHandler.removeCallbacks(autoDownloadRunnable)
            lastAutoSignature = ""
            setUrlTextSilently("")
            hideBanner()
        }
        binding.btnDownload.setOnClickListener { startDownloadFlow(fromAutoTrigger = false) }
        binding.btnCancel.setOnClickListener { cancelActiveDownload() }
        binding.btnUpdateEngine.setOnClickListener { updateEngine() }
        binding.btnRepairCovers.setOnClickListener { startRepairCoversFlow() }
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
                            val clamped = st.progress.coerceIn(0, 100)
                            binding.progressBar.isIndeterminate = false
                            binding.progressBar.progress = clamped
                            binding.tvProgressPct.text = "$clamped%"
                        } else {
                            binding.progressBar.isIndeterminate = true
                            binding.tvProgressPct.text = "•••"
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
                        if (st.clearInputOnSuccess && pendingQueueUrls.isEmpty()) {
                            lastAutoSignature = ""
                            setUrlTextSilently("")
                        }
                        refreshTrackList()
                        updateLinkCounter()

                        // Automatically launch queued links pasted while the previous download was running
                        if (pendingQueueUrls.isNotEmpty()) {
                            val nextBatch = pendingQueueUrls.toList()
                            pendingQueueUrls.clear()
                            startSpecificUrls(nextBatch)
                        }
                    }
                }
            }
        }
    }

    private fun setUrlTextSilently(text: String) {
        isProgrammaticTextChange = true
        binding.etUrl.setText(text)
        binding.etUrl.setSelection(text.length)
        isProgrammaticTextChange = false
        updateLinkCounter()
    }

    private fun updateLinkCounter() {
        val urls = extractUrls(binding.etUrl.text?.toString().orEmpty())
        val count = urls.size
        val displayCount = count.coerceAtMost(MAX_BATCH_SIZE)
        binding.tvLinkCount.text = "$displayCount / $MAX_BATCH_SIZE"
        val colorRes = when {
            count > MAX_BATCH_SIZE -> R.color.warning_amber
            count > 0 -> R.color.neon_cyan_bright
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
            binding.bottomNav.selectedItemId = R.id.nav_download
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val incoming = extractUrls(shared)
            if (incoming.isEmpty()) {
                appendOrSetText(shared.trim())
                showBanner("El texto compartido no contiene un enlace válido (https://…).", isError = true)
                return
            }
            if (incoming.any { DownloadService.isExplicitPlaylistUrl(it) }) {
                binding.switchPlaylist.isChecked = true
            }
            processIncomingUrlsImmediately(incoming)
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
            showBanner("El portapapeles no contiene un enlace válido (https://…).", isError = true)
            return
        }

        if (incoming.any { DownloadService.isExplicitPlaylistUrl(it) }) {
            binding.switchPlaylist.isChecked = true
        }
        processIncomingUrlsImmediately(incoming)
    }

    private fun processIncomingUrlsImmediately(incoming: List<String>) {
        autoDownloadHandler.removeCallbacks(autoDownloadRunnable)
        val joined = incoming.take(MAX_BATCH_SIZE).joinToString("\n")
        lastAutoSignature = joined
        setUrlTextSilently(joined)
        startDownloadFlow(fromAutoTrigger = true)
    }

    private fun appendOrSetText(value: String) {
        val current = binding.etUrl.text?.toString().orEmpty().trim()
        val updated = if (current.isEmpty()) value else "$current\n$value"
        setUrlTextSilently(updated)
    }

    private fun startDownloadFlow(fromAutoTrigger: Boolean = false) {
        if (isUpdatingEngine) return

        val allUrls = extractUrls(binding.etUrl.text?.toString().orEmpty())
        if (allUrls.isEmpty()) {
            if (!fromAutoTrigger) {
                showBanner("Pega 1 o hasta $MAX_BATCH_SIZE enlaces válidos de YouTube o YouTube Music (https://…).", isError = true)
            }
            return
        }

        startSpecificUrls(allUrls)
    }

    private fun startSpecificUrls(allUrls: List<String>) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestNeededPermissions()
            showBanner("Concede el permiso de almacenamiento y vuelve a intentar.", isError = true)
            return
        }

        val playlistSwitchOn = binding.switchPlaylist.isChecked
        val freshUrls = mutableListOf<String>()
        val duplicateTitles = mutableListOf<String>()

        for (url in allUrls.take(MAX_BATCH_SIZE)) {
            val isPlaylist = DownloadService.isExplicitPlaylistUrl(url) ||
                (playlistSwitchOn && url.contains("list=", ignoreCase = true))
            if (!isPlaylist) {
                val existingTitle = DownloadHistory.findDownloadedTitleByUrl(applicationContext, url)
                if (existingTitle != null) {
                    duplicateTitles.add(existingTitle)
                    continue
                }
            }
            freshUrls.add(url)
        }

        // Strict duplicate blocking: inform the user clearly and do not re-download
        if (freshUrls.isEmpty()) {
            val msg = when {
                duplicateTitles.size == 1 && duplicateTitles[0].isNotBlank() ->
                    "«${duplicateTitles[0]}» ya se descargó anteriormente y no se puede volver a descargar."
                duplicateTitles.size == 1 ->
                    "Esta canción ya se descargó anteriormente y no se puede volver a descargar."
                else ->
                    "Estas ${duplicateTitles.size} canciones ya se descargaron anteriormente y no se pueden volver a descargar."
            }
            showBanner(msg, isError = true)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }

        if (duplicateTitles.isNotEmpty()) {
            val skipMsg = "Se omitió ${duplicateTitles.size} canción(es) ya descargada(s). Descargando ${freshUrls.size} nueva(s)…"
            Toast.makeText(this, skipMsg, Toast.LENGTH_LONG).show()
        }

        // If a download is already running, queue the new songs to start automatically afterwards
        if (DownloadService.state.value.isRunning) {
            var queuedAdded = 0
            for (url in freshUrls) {
                if (pendingQueueUrls.size >= MAX_BATCH_SIZE) break
                if (!pendingQueueUrls.contains(url)) {
                    pendingQueueUrls.add(url)
                    queuedAdded++
                }
            }
            val queueMsg = if (queuedAdded > 0) {
                "Descarga en curso · $queuedAdded canción(es) en cola; iniciará automáticamente al terminar."
            } else {
                "Ese enlace ya está en la cola de descarga."
            }
            showBanner(queueMsg, isError = false)
            return
        }

        val truncatedCount = (allUrls.size - MAX_BATCH_SIZE).coerceAtLeast(0)
        val (formatExt, formatQuality, formatLabel) = when (binding.chipGroupFormat.checkedChipId) {
            R.id.chipMp3Mid -> Triple("mp3", "192K", "MP3 192 kbps")
            R.id.chipM4a -> Triple("m4a", "0", "M4A original")
            else -> Triple("mp3", "320K", "MP3 320 kbps")
        }

        if (duplicateTitles.isNotEmpty()) {
            showBanner(
                "${duplicateTitles.size} repetida(s) bloqueada(s). Iniciando ${freshUrls.size} nueva(s)…",
                isError = false
            )
        } else {
            hideBanner()
        }

        lastObservedSavedCount = 0
        setBusyState(true)
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Iniciando descarga automática…"

        val startIntent = DownloadService.createStartIntent(
            context = this,
            urls = ArrayList(freshUrls),
            formatExt = formatExt,
            formatQuality = formatQuality,
            formatLabel = formatLabel,
            includeMetadata = binding.switchMetadata.isChecked,
            playlistSwitchOn = playlistSwitchOn,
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
        binding.btnDownloadContainer.alpha = 0.55f
        binding.progressContainer.visibility = View.VISIBLE
        binding.btnCancel.visibility = View.GONE
        binding.tvTelemetryLabel.text = "ACTUALIZANDO MOTOR"
        binding.tvProgressPct.text = "•••"
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = "Buscando actualización de yt-dlp…"
        binding.spectrumWave.setActive(true)
        binding.cyberAtmosphere.setBoostActive(true)
        setLiveDotPulsing(true)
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
                binding.tvTelemetryLabel.text = "MOTOR TURBO ACTIVO"
                binding.btnCancel.visibility = View.VISIBLE
                binding.btnUpdateEngine.isEnabled = true
                binding.btnDownload.isEnabled = true
                binding.btnDownloadContainer.alpha = 1f
                binding.spectrumWave.setActive(false)
                binding.cyberAtmosphere.setBoostActive(false)
                setLiveDotPulsing(false)
            }
        }
    }

    private fun startRepairCoversFlow() {
        if (isRepairing) return
        val targets = allTracks.filter { it.needsAlbumRepair }
        if (targets.isEmpty()) {
            showLibraryBanner("¡Todo listo! Todas tus canciones ya tienen un álbum único.", isError = false)
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Reparar carátulas")
            .setMessage(
                "Se encontraron ${targets.size} canción(es) con el álbum «Ritmo» o vacío.\n\n" +
                    "Ritmo actualizará su etiqueta interna de álbum sin perder calidad ni borrar tu música para que cada canción muestre su propia portada."
            )
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Reparar") { _, _ ->
                executeRepairBatch(targets, allowPermissionPrompt = true)
            }
            .show()
    }

    private fun executeRepairBatch(targets: List<SavedTrack>, allowPermissionPrompt: Boolean) {
        isRepairing = true
        setRepairBusy(true)
        binding.tvLibraryBanner.visibility = View.GONE
        binding.tvRepairStatus.text = "Preparando reparación de ${targets.size} canción(es)…"

        lifecycleScope.launch {
            try {
                RitmoApp.ensureEngineReady(applicationContext)
                var repaired = 0
                var failed = 0
                val needsPermission = mutableListOf<SavedTrack>()

                for ((idx, track) in targets.withIndex()) {
                    binding.tvRepairStatus.text = "Reparando ${idx + 1} / ${targets.size}…"
                    val result = withContext(Dispatchers.IO) {
                        MediaPublisher.repairTrackAlbum(applicationContext, track)
                    }
                    when (result) {
                        is RepairResult.Repaired -> repaired++
                        is RepairResult.NeedsPermission -> needsPermission.add(track)
                        is RepairResult.Failed -> failed++
                    }
                }

                if (needsPermission.isNotEmpty() && allowPermissionPrompt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pendingRepairTracks = needsPermission
                    val uris = needsPermission.map { it.uri }
                    val pi = MediaStore.createWriteRequest(contentResolver, uris)
                    writeRequestLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                    return@launch
                }

                adapter.clearCache()
                refreshTrackList()
                val msg = buildString {
                    append("¡Listo! $repaired canción(es) reparada(s).")
                    if (needsPermission.isNotEmpty()) append(" ${needsPermission.size} requieren permiso de Android.")
                    if (failed > 0) append(" $failed con error.")
                    if (repaired > 0) append("\nSi tu reproductor aún muestra la portada vieja, borra solo el caché de ese reproductor.")
                }
                showLibraryBanner(msg, isError = repaired == 0 && (failed > 0 || needsPermission.isNotEmpty()))
            } catch (e: Exception) {
                showLibraryBanner("No se pudieron reparar las carátulas: ${e.message?.take(120)}", isError = true)
            } finally {
                if (pendingRepairTracks.isEmpty()) {
                    isRepairing = false
                    setRepairBusy(false)
                }
            }
        }
    }

    private fun setRepairBusy(busy: Boolean) {
        isRepairing = busy
        binding.btnRepairCovers.isEnabled = !busy
        binding.repairProgressBox.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun refreshTrackList() {
        lifecycleScope.launch {
            val tracks = withContext(Dispatchers.IO) {
                MediaPublisher.listTracks(applicationContext)
            }
            allTracks = tracks
            val legacyCount = tracks.count { it.needsAlbumRepair }
            binding.tvLibrarySubtitle.text = when {
                tracks.isEmpty() -> "0 canciones en Música/Ritmo"
                legacyCount > 0 -> "${tracks.size} canciones · $legacyCount con álbum «Ritmo»"
                else -> "${tracks.size} canciones en Música/Ritmo"
            }

            // Show subtle badge count on Library tab
            val badge = binding.bottomNav.getOrCreateBadge(R.id.nav_library)
            if (tracks.isEmpty()) {
                badge.isVisible = false
            } else {
                badge.isVisible = true
                badge.number = tracks.size
                badge.backgroundColor = ContextCompat.getColor(this@MainActivity, R.color.neon_magenta)
                badge.badgeTextColor = ContextCompat.getColor(this@MainActivity, R.color.on_cta)
            }

            applySearchFilter()
        }
    }

    private fun applySearchFilter() {
        val query = binding.etSearch.text?.toString().orEmpty().trim()
        val filtered = if (query.isEmpty()) {
            allTracks
        } else {
            allTracks.filter { track ->
                track.title.contains(query, ignoreCase = true) ||
                    track.artist.contains(query, ignoreCase = true) ||
                    track.album.contains(query, ignoreCase = true)
            }
        }

        adapter.submitList(filtered)
        val isEmpty = filtered.isEmpty()
        binding.emptyLibraryBox.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.rvTracks.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.tvEmptyTracks.text = if (query.isNotEmpty() && allTracks.isNotEmpty()) {
            getString(R.string.empty_search)
        } else {
            getString(R.string.empty_tracks)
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

    private fun shareTrack(track: SavedTrack) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = track.mimeType
            putExtra(Intent.EXTRA_STREAM, track.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "Compartir canción"))
        } catch (_: Exception) {
            Toast.makeText(this, "No se pudo abrir el menú de compartir.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteTrack(track: SavedTrack) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Eliminar canción")
            .setMessage("¿Seguro que quieres borrar «${track.title}» de Música/Ritmo?")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Eliminar") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val deleted = withContext(Dispatchers.IO) {
                            MediaPublisher.deleteTrack(applicationContext, track)
                        }
                        if (deleted) {
                            DownloadHistory.removeByTitle(applicationContext, track.title)
                            adapter.clearCache()
                            refreshTrackList()
                            showLibraryBanner("Canción eliminada.", isError = false)
                        } else {
                            showLibraryBanner("No se pudo eliminar la canción.", isError = true)
                        }
                    } catch (_: SecurityException) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            pendingDeleteTrack = track
                            val pi = MediaStore.createDeleteRequest(contentResolver, listOf(track.uri))
                            deleteRequestLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                        } else {
                            showLibraryBanner("Sin permiso para eliminar este archivo.", isError = true)
                        }
                    }
                }
            }
            .show()
    }

    private fun setBusyState(busy: Boolean) {
        binding.btnDownload.isEnabled = !busy
        binding.btnDownloadContainer.alpha = if (busy) 0.55f else 1f
        binding.btnUpdateEngine.isEnabled = !busy
        binding.btnPaste.isEnabled = true
        binding.btnClear.isEnabled = true
        binding.switchPlaylist.isEnabled = !busy
        binding.switchMetadata.isEnabled = !busy
        binding.progressContainer.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        binding.spectrumWave.setActive(busy)
        binding.cyberAtmosphere.setBoostActive(busy)
        setLiveDotPulsing(busy)
    }

    private fun setLiveDotPulsing(active: Boolean) {
        if (active) {
            if (livePulseAnimator?.isRunning != true) {
                livePulseAnimator = ObjectAnimator.ofFloat(binding.dotLivePulse, View.ALPHA, 1f, 0.25f).apply {
                    duration = 700L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            livePulseAnimator?.cancel()
            livePulseAnimator = null
            binding.dotLivePulse.alpha = 1f
        }
    }

    private fun showBanner(message: String, isError: Boolean) {
        binding.tvBanner.visibility = View.VISIBLE
        binding.tvBanner.text = message
        binding.tvBanner.setBackgroundResource(if (isError) R.drawable.bg_banner_error else R.drawable.bg_banner_ok)
        binding.tvBanner.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error_red else R.color.accent_bright)
        )
    }

    private fun hideBanner() {
        binding.tvBanner.visibility = View.GONE
    }

    private fun showLibraryBanner(message: String, isError: Boolean) {
        binding.tvLibraryBanner.visibility = View.VISIBLE
        binding.tvLibraryBanner.text = message
        binding.tvLibraryBanner.setBackgroundResource(if (isError) R.drawable.bg_banner_error else R.drawable.bg_banner_ok)
        binding.tvLibraryBanner.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.error_red else R.color.accent_bright)
        )
    }

    private fun extractUrls(text: String): List<String> {
        return URL_REGEX.findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ')') }
            .distinct()
            .toList()
    }
}
