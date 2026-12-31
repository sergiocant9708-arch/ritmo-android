package com.ritmo.musicdownloader

import android.graphics.Bitmap
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupMenu
import androidx.recyclerview.widget.RecyclerView
import com.ritmo.musicdownloader.databinding.ItemTrackBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class TrackAdapter(
    private val onPlayClick: (SavedTrack) -> Unit,
    private val onShareClick: (SavedTrack) -> Unit,
    private val onDeleteClick: (SavedTrack) -> Unit
) : RecyclerView.Adapter<TrackAdapter.TrackViewHolder>() {

    private val items = mutableListOf<SavedTrack>()
    private val adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val coverCache = object : LruCache<String, Bitmap>(48) {}

    fun submitList(newItems: List<SavedTrack>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun clearCache() {
        coverCache.evictAll()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TrackViewHolder {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TrackViewHolder(binding)
    }

    override fun onBindViewHolder(holder: TrackViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class TrackViewHolder(
        private val binding: ItemTrackBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var coverJob: Job? = null

        fun bind(track: SavedTrack) {
            binding.tvTitle.text = track.title
            binding.tvArtist.text = track.artist.ifBlank { "Artista desconocido" }

            val ext = track.fileName.substringAfterLast('.', "AUDIO").uppercase(Locale.ROOT)
            val sizeMb = track.sizeBytes / (1024.0 * 1024.0)
            binding.tvMeta.text = String.format(Locale.getDefault(), "%s · %.1f MB", ext, sizeMb)
            binding.tvLegacyBadge.visibility = if (track.needsAlbumRepair) View.VISIBLE else View.GONE

            // Load true embedded album art (bypasses Android MediaStore's grouped album_id cache)
            coverJob?.cancel()
            val cacheKey = track.uri.toString()
            binding.ivCover.tag = cacheKey
            val cached = coverCache.get(cacheKey)
            if (cached != null) {
                showCover(cached)
            } else {
                showPlaceholder()
                val ctx = binding.root.context.applicationContext
                val targetPx = (52 * binding.root.resources.displayMetrics.density).toInt().coerceAtLeast(96)
                coverJob = adapterScope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        MediaPublisher.loadEmbeddedCover(ctx, track.uri, targetPx)
                    }
                    if (bmp != null) {
                        coverCache.put(cacheKey, bmp)
                    }
                    if (binding.ivCover.tag == cacheKey && bmp != null) {
                        showCover(bmp)
                    }
                }
            }

            binding.btnPlayTrack.setOnClickListener { onPlayClick(track) }
            binding.root.setOnClickListener { onPlayClick(track) }
            binding.btnMoreTrack.setOnClickListener { view ->
                PopupMenu(view.context, view).apply {
                    menuInflater.inflate(R.menu.track_item_menu, menu)
                    setOnMenuItemClickListener { item ->
                        when (item.itemId) {
                            R.id.action_play -> {
                                onPlayClick(track)
                                true
                            }
                            R.id.action_share -> {
                                onShareClick(track)
                                true
                            }
                            R.id.action_delete -> {
                                onDeleteClick(track)
                                true
                            }
                            else -> false
                        }
                    }
                    show()
                }
            }
        }

        private fun showCover(bitmap: Bitmap) {
            binding.ivCover.imageTintList = null
            binding.ivCover.setPadding(0, 0, 0, 0)
            binding.ivCover.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            binding.ivCover.setImageBitmap(bitmap)
        }

        private fun showPlaceholder() {
            val pad = (14 * binding.root.resources.displayMetrics.density).toInt()
            binding.ivCover.imageTintList = androidx.core.content.ContextCompat.getColorStateList(
                binding.root.context,
                R.color.neon_cyan_bright
            )
            binding.ivCover.setPadding(pad, pad, pad, pad)
            binding.ivCover.scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            binding.ivCover.setImageResource(R.drawable.ic_music_note)
        }
    }
}
