package com.lynx.proxyvpn.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.lynx.proxyvpn.databinding.ItemProxyBinding
import com.lynx.proxyvpn.model.ProxyServer

class ProxyAdapter(
    private val onSelect: (ProxyServer) -> Unit,
    private val onFavoriteToggle: (ProxyServer) -> Unit,
    private val onCopyProxy: (ProxyServer) -> Unit
) : RecyclerView.Adapter<ProxyAdapter.ProxyViewHolder>() {

    private val items = mutableListOf<ProxyServer>()
    private var selectedKey: String? = null

    fun submitList(list: List<ProxyServer>, selected: ProxyServer?) {
        items.clear()
        items.addAll(list)
        selectedKey = selected?.uniqueKey
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProxyViewHolder {
        val binding = ItemProxyBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ProxyViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ProxyViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ProxyViewHolder(private val binding: ItemProxyBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(proxy: ProxyServer) {
            binding.tvProxyAddress.text = proxy.address
            binding.tvProxyType.text = proxy.type.name
            binding.tvProxyCountry.text = "${proxy.countryFlag} ${proxy.country}"
            binding.tvProxyAnonymity.text = proxy.anonymity
            binding.tvFavStar.text = if (proxy.isFavorite) "★" else "☆"

            if (proxy.latencyMs >= 0) {
                binding.tvProxyLatency.text = "${proxy.latencyMs} ms"
                val color = when {
                    proxy.latencyMs < 300 -> Color.parseColor("#10B981")
                    proxy.latencyMs < 900 -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
                binding.tvProxyLatency.setTextColor(color)
            } else {
                binding.tvProxyLatency.text = "يدوي"
                binding.tvProxyLatency.setTextColor(Color.parseColor("#94A3B8"))
            }

            val isSelected = proxy.uniqueKey == selectedKey
            binding.btnSelectProxy.text = if (isSelected) "محدد ✓" else "اختيار"
            binding.btnSelectProxy.setOnClickListener {
                selectedKey = proxy.uniqueKey
                notifyDataSetChanged()
                onSelect(proxy)
            }
            binding.tvFavStar.setOnClickListener {
                proxy.isFavorite = !proxy.isFavorite
                notifyItemChanged(bindingAdapterPosition)
                onFavoriteToggle(proxy)
            }
            binding.root.setOnLongClickListener {
                onCopyProxy(proxy)
                true
            }
        }
    }
}
