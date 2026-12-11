package com.example.mclightingapp

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mclightingapp.databinding.ListItemDeviceBinding
import kotlinx.coroutines.flow.MutableStateFlow

internal object ControllerUiState {
    val connected = MutableStateFlow<DevListItem?>(null)
    val selected = MutableStateFlow<DevListItem?>(null)
}

class RcAdapter(private val listener: Listener, private val discovery: Boolean = false) :
    ListAdapter<DevListItem, RcAdapter.ItemHolder>(ItemComparator()) {

    var details: (DevListItem) -> Int? = { null }
    var selected: (DevListItem) -> Boolean = { false }

    class ItemHolder(val binding: ListItemDeviceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ItemHolder(
        ListItemDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
    )

    override fun onBindViewHolder(holder: ItemHolder, position: Int) = with(holder.binding) {
        val item = getItem(position)
        val context = root.context
        val name = item.userName ?: item.name
        val status = details(item)
        txtName.text = name
        txtIp.text = item.firmwareVersion?.let {
            context.getString(R.string.device_metadata, item.ip, context.getString(R.string.firmware_version, it))
        } ?: item.ip
        txtStatus.isVisible = status != null
        status?.let(txtStatus::setText)
        txtStatus.setTextColor(ContextCompat.getColor(context, when (status) {
            R.string.connected, R.string.available, R.string.saved -> R.color.accent
            R.string.offline -> R.color.error
            else -> R.color.muted
        }))
        val isSelected = selected(item)
        txtSelected.isVisible = isSelected
        root.backgroundTintList = if (isSelected) ContextCompat.getColorStateList(context, R.color.selected) else null
        deviceAction.isVisible = !discovery || status != R.string.saved
        deviceAction.setImageResource(if (discovery) R.drawable.exeland_add else R.drawable.exeland_more)
        deviceAction.contentDescription = context.getString(
            if (discovery) R.string.add_found else R.string.device_actions, name
        )
        deviceAction.setOnClickListener {
            if (discovery) listener.onClick(item) else listener.onLongClick(item)
        }
        root.setOnClickListener { listener.onClick(item) }
        root.setOnLongClickListener { listener.onLongClick(item) }
    }

    class ItemComparator : DiffUtil.ItemCallback<DevListItem>() {
        override fun areItemsTheSame(oldItem: DevListItem, newItem: DevListItem) = oldItem.sameDevice(newItem)
        override fun areContentsTheSame(oldItem: DevListItem, newItem: DevListItem) = oldItem == newItem
    }

    interface Listener {
        fun onClick(item: DevListItem)
        fun onLongClick(item: DevListItem): Boolean = false
    }
}
