package com.questcast.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.questcast.app.R
import com.questcast.app.protocol.AppEntry

class AppGridAdapter(
    private val onAppClicked: (AppEntry) -> Unit
) : RecyclerView.Adapter<AppGridAdapter.AppViewHolder>() {

    private var apps: List<AppEntry> = emptyList()

    fun submitList(newApps: List<AppEntry>) {
        apps = newApps
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return AppViewHolder(view)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(apps[position], position, onAppClicked)
    }

    override fun getItemCount(): Int = apps.size

    class AppViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvInitial: TextView = itemView.findViewById(R.id.tvAppInitial)
        private val tvName: TextView = itemView.findViewById(R.id.tvAppName)
        private val tvPackage: TextView = itemView.findViewById(R.id.tvAppPackage)

        init {
            installFocusScale(itemView)
        }

        fun bind(entry: AppEntry, position: Int, onAppClicked: (AppEntry) -> Unit) {
            val label = entry.appName.ifBlank { entry.packageName }
            tvInitial.text = label.firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            val badgeBg = when (position % 3) {
                0 -> R.drawable.bg_icon_cast
                1 -> R.drawable.bg_icon_handoff
                else -> R.drawable.bg_icon_control
            }
            tvInitial.setBackgroundResource(badgeBg)
            tvName.text = label
            tvPackage.text = entry.packageName
            itemView.setOnClickListener { onAppClicked(entry) }
        }
    }
}
