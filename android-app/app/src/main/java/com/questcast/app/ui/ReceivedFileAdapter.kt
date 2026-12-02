package com.questcast.app.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.questcast.app.R
import com.questcast.app.protocol.FileTransferEntry
import java.util.Locale

class ReceivedFileAdapter(
    private val onOpenOrInstall: (FileTransferEntry) -> Unit,
    private val onDelete: (FileTransferEntry) -> Unit
) : RecyclerView.Adapter<ReceivedFileAdapter.FileViewHolder>() {

    private val items = mutableListOf<FileTransferEntry>()

    fun submitList(files: List<FileTransferEntry>) {
        items.clear()
        items.addAll(files)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_received_file, parent, false)
        return FileViewHolder(view)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        val entry = items[position]
        val ctx = holder.itemView.context

        holder.tvFileName.text = entry.fileName
        val src = entry.sourceDevice.ifBlank { ctx.getString(R.string.file_source_nearby) }
        holder.tvFileMeta.text = ctx.getString(R.string.file_meta_fmt, formatFileSize(entry.sizeBytes), src)

        if (entry.isApk) {
            holder.tvFileKindBadge.text = ctx.getString(R.string.file_kind_apk)
            holder.tvFileKindBadge.setBackgroundResource(R.drawable.bg_pill_badge_green)
            holder.tvFileKindBadge.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green_dark))
            holder.btnInstallOrOpenFile.text = ctx.getString(R.string.file_action_install)
        } else {
            holder.tvFileKindBadge.text = ctx.getString(R.string.file_kind_regular)
            holder.tvFileKindBadge.setBackgroundResource(R.drawable.bg_pill_badge)
            holder.tvFileKindBadge.setTextColor(ContextCompat.getColor(ctx, R.color.brand_indigo))
            holder.btnInstallOrOpenFile.text = ctx.getString(R.string.file_action_open)
        }
        holder.btnInstallOrOpenFile.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.text_primary))

        holder.btnInstallOrOpenFile.setOnClickListener { onOpenOrInstall(entry) }
        holder.btnDeleteFile.text = ctx.getString(R.string.file_action_delete)
        holder.btnDeleteFile.setOnClickListener { onDelete(entry) }
    }

    override fun getItemCount(): Int = items.size

    class FileViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvFileKindBadge: TextView = view.findViewById(R.id.tvFileKindBadge)
        val tvFileName: TextView = view.findViewById(R.id.tvFileName)
        val tvFileMeta: TextView = view.findViewById(R.id.tvFileMeta)
        val btnInstallOrOpenFile: MaterialButton = view.findViewById(R.id.btnInstallOrOpenFile)
        val btnDeleteFile: MaterialButton = view.findViewById(R.id.btnDeleteFile)

        init {
            installFocusScale(btnInstallOrOpenFile, btnDeleteFile)
        }
    }

    companion object {
        fun formatFileSize(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
                bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
