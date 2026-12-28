package com.ritmo.musicdownloader

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.ritmo.musicdownloader.databinding.ItemTrackBinding
import java.util.Locale

class TrackAdapter(
    private val onPlayClick: (SavedTrack) -> Unit
) : RecyclerView.Adapter<TrackAdapter.TrackViewHolder>() {

    private val items = mutableListOf<SavedTrack>()

    fun submitList(newItems: List<SavedTrack>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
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

        fun bind(track: SavedTrack) {
            binding.tvTitle.text = track.title
            val ext = track.fileName.substringAfterLast('.', "AUDIO").uppercase(Locale.ROOT)
            val sizeMb = track.sizeBytes / (1024.0 * 1024.0)
            binding.tvMeta.text = String.format(Locale.getDefault(), "%s · %.1f MB", ext, sizeMb)
            binding.btnPlayTrack.setOnClickListener { onPlayClick(track) }
            binding.root.setOnClickListener { onPlayClick(track) }
        }
    }
}
