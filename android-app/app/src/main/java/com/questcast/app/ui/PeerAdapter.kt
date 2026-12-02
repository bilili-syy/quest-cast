package com.questcast.app.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.questcast.app.R
import com.questcast.app.discovery.PeerInfo

class PeerAdapter(
    private val actionLabel: String,
    private val onConnectClicked: (PeerInfo) -> Unit
) : RecyclerView.Adapter<PeerAdapter.PeerViewHolder>() {

    private var items: List<PeerInfo> = emptyList()

    fun submitList(newItems: List<PeerInfo>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun currentPeers(): List<PeerInfo> = items

    fun firstPeerOrNull(): PeerInfo? = items.firstOrNull()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PeerViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_peer, parent, false)
        return PeerViewHolder(view)
    }

    override fun onBindViewHolder(holder: PeerViewHolder, position: Int) {
        val peer = items[position]
        holder.bind(peer, actionLabel, onConnectClicked)
    }

    override fun getItemCount(): Int = items.size

    class PeerViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvPeerType: TextView = itemView.findViewById(R.id.tvPeerType)
        private val tvPeerName: TextView = itemView.findViewById(R.id.tvPeerName)
        private val tvPeerAddress: TextView = itemView.findViewById(R.id.tvPeerAddress)
        private val tvPeerStatus: TextView = itemView.findViewById(R.id.tvPeerStatus)
        private val btnConnect: MaterialButton = itemView.findViewById(R.id.btnConnectPeer)

        init {
            installFocusScale(itemView, btnConnect)
        }

        fun bind(peer: PeerInfo, actionLabel: String, onConnectClicked: (PeerInfo) -> Unit) {
            val ctx = itemView.context
            tvPeerType.text = friendlyDeviceType(ctx, peer.deviceType)
            if (peer.deviceType.equals("PHONE", ignoreCase = true)) {
                tvPeerType.setBackgroundResource(R.drawable.bg_pill_badge_green)
                tvPeerType.setTextColor(ContextCompat.getColor(ctx, R.color.accent_green_dark))
            } else {
                tvPeerType.setBackgroundResource(R.drawable.bg_pill_badge)
                tvPeerType.setTextColor(ContextCompat.getColor(ctx, R.color.brand_indigo))
            }

            tvPeerName.text = peer.deviceName
            tvPeerAddress.text = peer.ipAddress

            val statusParts = mutableListOf<String>()
            statusParts.add(
                ctx.getString(
                    if (peer.streaming) R.string.peer_status_casting else R.string.peer_status_ready
                )
            )
            if (peer.controlEnabled) statusParts.add(ctx.getString(R.string.peer_status_control_ready))
            tvPeerStatus.text = statusParts.joinToString(" · ")
            val colorRes = if (peer.streaming || peer.controlEnabled) {
                R.color.accent_green_dark
            } else {
                R.color.text_secondary
            }
            tvPeerStatus.setTextColor(ContextCompat.getColor(ctx, colorRes))

            btnConnect.text = actionLabel
            btnConnect.setOnClickListener { onConnectClicked(peer) }
            itemView.setOnClickListener { onConnectClicked(peer) }
        }

        private fun friendlyDeviceType(ctx: Context, raw: String): String = when (raw.uppercase()) {
            "QUEST" -> ctx.getString(R.string.device_type_quest)
            "TV" -> ctx.getString(R.string.device_type_tv)
            "PHONE" -> ctx.getString(R.string.device_type_phone)
            "TABLET" -> ctx.getString(R.string.device_type_tablet)
            "DESKTOP", "PC", "WINDOWS", "MACOS", "LINUX" -> ctx.getString(R.string.device_type_desktop)
            else -> ctx.getString(R.string.device_type_generic)
        }
    }
}
