package com.krossreg.frostbooksplayer.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.mediarouter.media.MediaRouter
import androidx.recyclerview.widget.RecyclerView
import com.krossreg.frostbooksplayer.R
import com.vmichalak.sonoscontroller.SonosDevice

/** A selectable casting destination shown in the unified device dialog. */
sealed class CastTarget {
    abstract val title: String
    abstract val subtitle: String

    data class Sonos(val device: SonosDevice, override val title: String) : CastTarget() {
        override val subtitle: String get() = "Sonos"
    }

    data class Cast(val route: MediaRouter.RouteInfo) : CastTarget() {
        override val title: String get() = route.name
        override val subtitle: String get() = "Chromecast"
    }

    /** Stop remote playback and resume on the phone. */
    data object Disconnect : CastTarget() {
        override val title: String get() = "Play on this phone"
        override val subtitle: String get() = "Stop casting"
    }
}

class CastDeviceAdapter(
    private val onClick: (CastTarget) -> Unit
) : RecyclerView.Adapter<CastDeviceAdapter.ViewHolder>() {

    private val items = mutableListOf<CastTarget>()

    fun submit(newItems: List<CastTarget>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.deviceIcon)
        val title: TextView = view.findViewById(R.id.deviceName)
        val subtitle: TextView = view.findViewById(R.id.deviceType)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_cast_device, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.title.text = item.title
        holder.subtitle.text = item.subtitle
        holder.icon.setImageResource(R.drawable.ic_cast)
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size
}
