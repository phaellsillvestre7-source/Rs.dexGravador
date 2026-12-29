package com.rs.dexgravador.ui

import android.graphics.Bitmap
import android.os.Build
import android.util.Size
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.rs.dexgravador.R
import com.rs.dexgravador.databinding.ItemRecordingBinding
import com.rs.dexgravador.model.SavedRecording
import com.rs.dexgravador.util.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RecordingsAdapter(
    private val scope: CoroutineScope,
    private val onPlay: (SavedRecording) -> Unit,
    private val onShare: (SavedRecording) -> Unit,
    private val onDelete: (SavedRecording) -> Unit
) : RecyclerView.Adapter<RecordingsAdapter.ViewHolder>() {

    private val items = mutableListOf<SavedRecording>()

    fun submitList(newItems: List<SavedRecording>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemRecordingBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemRecordingBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: SavedRecording) {
            binding.tvRecName.text = item.displayName
            val duration = if (item.durationMs > 0) FormatUtils.formatElapsed(item.durationMs) else "--:--"
            val size = FormatUtils.formatFileSize(item.sizeBytes)
            val res = if (item.width > 0 && item.height > 0) "${item.width}×${item.height}" else ""
            val date = FormatUtils.formatDate(item.dateAddedSec)
            binding.tvRecMeta.text = listOf(duration, res, size, date)
                .filter { it.isNotBlank() }
                .joinToString(" • ")

            binding.imgThumb.tag = item.uri
            binding.imgThumb.setImageResource(R.drawable.ic_video)
            val ctx = binding.root.context.applicationContext
            scope.launch {
                val bmp: Bitmap? = withContext(Dispatchers.IO) {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ctx.contentResolver.loadThumbnail(item.uri, Size(192, 128), null)
                        } else {
                            null
                        }
                    } catch (_: Throwable) {
                        null
                    }
                }
                if (bmp != null && binding.imgThumb.tag == item.uri) {
                    binding.imgThumb.setImageBitmap(bmp)
                }
            }

            binding.root.setOnClickListener { onPlay(item) }
            binding.btnPlayRec.setOnClickListener { onPlay(item) }
            binding.btnShareRec.setOnClickListener { onShare(item) }
            binding.btnDeleteRec.setOnClickListener { onDelete(item) }
        }
    }
}
