package com.lynx.proxyvpn.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.lynx.proxyvpn.databinding.ItemAppBinding
import com.lynx.proxyvpn.model.AppInfo

class AppAdapter(
    private val onToggle: () -> Unit
) : RecyclerView.Adapter<AppAdapter.AppViewHolder>() {

    private var allApps = listOf<AppInfo>()
    private var filteredApps = listOf<AppInfo>()

    fun submitApps(apps: List<AppInfo>) {
        allApps = apps
        filteredApps = apps
        notifyDataSetChanged()
    }

    fun filter(query: String) {
        val q = query.trim().lowercase()
        filteredApps = if (q.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.appName.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder {
        val binding = ItemAppBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return AppViewHolder(binding)
    }

    override fun onBindViewHolder(holder: AppViewHolder, position: Int) {
        holder.bind(filteredApps[position])
    }

    override fun getItemCount(): Int = filteredApps.size

    inner class AppViewHolder(private val binding: ItemAppBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(app: AppInfo) {
            binding.tvAppName.text = app.appName
            binding.tvPackageName.text = app.packageName
            binding.ivAppIcon.setImageDrawable(app.icon)

            binding.cbAppSelected.setOnCheckedChangeListener(null)
            binding.cbAppSelected.isChecked = app.isSelected
            binding.cbAppSelected.setOnCheckedChangeListener { _, isChecked ->
                app.isSelected = isChecked
                onToggle()
            }
            binding.root.setOnClickListener {
                app.isSelected = !app.isSelected
                binding.cbAppSelected.isChecked = app.isSelected
                onToggle()
            }
        }
    }
}
