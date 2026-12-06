package com.lynx.proxyvpn

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.lynx.proxyvpn.databinding.ActivityMainBinding
import com.lynx.proxyvpn.model.AppInfo
import com.lynx.proxyvpn.model.ProxyServer
import com.lynx.proxyvpn.model.ProxyType
import com.lynx.proxyvpn.network.ProxyFetcher
import com.lynx.proxyvpn.ui.AppAdapter
import com.lynx.proxyvpn.ui.ProxyAdapter
import com.lynx.proxyvpn.vpn.ProxyVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var proxyAdapter: ProxyAdapter
    private lateinit var appAdapter: AppAdapter

    private val allProxies = mutableListOf<ProxyServer>()
    private val favoriteKeys = mutableSetOf<String>()
    private val installedApps = mutableListOf<AppInfo>()
    private val blockedDomains = mutableListOf<String>()

    private var selectedProxy: ProxyServer? = null
    private var selectedDns = "1.1.1.1"
    private var selectedMtu = 1500
    private var appMode = 0
    private var currentFilterType = "ALL"
    private var baseTotalUsage = 0L

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnService()
        } else {
            Toast.makeText(this, "يجب منح إذن الـ VPN للاتصال", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadPreferences()
        requestNotificationPermissionIfNeeded()
        setupBottomNavigation()
        setupVpnTab()
        setupProxiesTab()
        setupAppsTab()
        setupToolsTab()
        loadInstalledApps()

        ProxyVpnService.statusListener = { running, tx, rx, blk, txSpd, rxSpd, sec, active ->
            runOnUiThread {
                updateConnectionUi(running, tx, rx, blk, txSpd, rxSpd, sec, active)
            }
        }
        ProxyVpnService.logListener = {
            runOnUiThread { refreshTrafficLogs() }
        }

        updateConnectionUi(
            ProxyVpnService.isRunning,
            ProxyVpnService.txBytes,
            ProxyVpnService.rxBytes,
            ProxyVpnService.blockedCount,
            ProxyVpnService.txSpeedBps,
            ProxyVpnService.rxSpeedBps,
            ProxyVpnService.sessionSec,
            ProxyVpnService.currentProxy ?: selectedProxy
        )
        refreshTrafficLogs()
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences("lynx_prefs", MODE_PRIVATE)
        favoriteKeys.addAll(prefs.getStringSet("favorites", emptySet()) ?: emptySet())
        selectedDns = prefs.getString("dns", "1.1.1.1") ?: "1.1.1.1"
        selectedMtu = prefs.getInt("mtu", 1500)
        binding.btnSelectDns.text = "DNS: $selectedDns"
        binding.btnSelectMtu.text = "MTU: $selectedMtu"
        binding.switchAutoReconnect.isChecked = prefs.getBoolean("auto_reconnect", false)
        baseTotalUsage = prefs.getLong("total_usage", 0L)
        binding.tvTotalUsage.text = "الاستهلاك التراكمي: ${formatBytes(baseTotalUsage)}"
    }

    private fun savePreferences() {
        val prefs = getSharedPreferences("lynx_prefs", MODE_PRIVATE).edit()
        prefs.putStringSet("favorites", favoriteKeys)
        prefs.putString("dns", selectedDns)
        prefs.putInt("mtu", selectedMtu)
        prefs.putBoolean("auto_reconnect", binding.switchAutoReconnect.isChecked)
        selectedProxy?.let {
            prefs.putString("last_host", it.host)
            prefs.putInt("last_port", it.port)
            prefs.putString("last_type", it.type.name)
        }
        prefs.apply()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.layoutVpnTab.visibility = if (item.itemId == R.id.nav_vpn) View.VISIBLE else View.GONE
            binding.layoutProxiesTab.visibility = if (item.itemId == R.id.nav_proxies) View.VISIBLE else View.GONE
            binding.layoutAppsTab.visibility = if (item.itemId == R.id.nav_apps) View.VISIBLE else View.GONE
            binding.layoutToolsTab.visibility = if (item.itemId == R.id.nav_tools) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupVpnTab() {
        binding.btnToggleVpn.setOnClickListener {
            if (ProxyVpnService.isRunning) {
                startService(Intent(this, ProxyVpnService::class.java).apply {
                    action = ProxyVpnService.ACTION_STOP
                })
            } else {
                val p = selectedProxy
                if (p == null) {
                    Toast.makeText(this, "اختر بروكسي أو اضغط الأسرع ⚡", Toast.LENGTH_SHORT).show()
                    binding.bottomNav.selectedItemId = R.id.nav_proxies
                    return@setOnClickListener
                }
                if (binding.switchPreHealthCheck.isChecked) {
                    Toast.makeText(this, "جاري فحص تمرير البروكسي قبل الاتصال...", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        val alive = ProxyFetcher.testProxy(p)
                        withContext(Dispatchers.Main) {
                            if (alive != null) {
                                prepareAndStartVpn()
                            } else {
                                Toast.makeText(this@MainActivity, "البروكسي لا يمرر الإنترنت، جرب بروكسي آخر أو اضغط الأسرع ⚡", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } else {
                    prepareAndStartVpn()
                }
            }
        }

        binding.btnSmartBestPing.setOnClickListener {
            Toast.makeText(this, "جاري البحث عن أسرع بروكسي فعّال والاتصال...", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val live = ProxyFetcher.fetchAndTestLiveProxies(maxCandidates = 100)
                if (live.isNotEmpty()) {
                    allProxies.clear()
                    allProxies.addAll(live)
                    ProxyVpnService.fallbackProxies.clear()
                    ProxyVpnService.fallbackProxies.addAll(live)
                    selectedProxy = live.first()
                    applyProxyFilter()
                    prepareAndStartVpn()
                } else {
                    Toast.makeText(this@MainActivity, "تعذر إيجاد بروكسي حي حالياً", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnCheckIp.setOnClickListener {
            binding.tvIpCheckResult.text = "جاري فحص الـ IP العام..."
            lifecycleScope.launch {
                val res = ProxyFetcher.checkPublicIp(if (ProxyVpnService.isRunning) selectedProxy else null)
                binding.tvIpCheckResult.text = res
            }
        }

        binding.btnSpeedTest.setOnClickListener {
            binding.tvIpCheckResult.text = "جاري قياس سرعة التحميل الفعلية..."
            lifecycleScope.launch {
                val res = ProxyFetcher.runSpeedTest(if (ProxyVpnService.isRunning) selectedProxy else null)
                binding.tvIpCheckResult.text = res
            }
        }

        binding.btnResetUsage.setOnClickListener {
            baseTotalUsage = 0L
            getSharedPreferences("lynx_prefs", MODE_PRIVATE).edit().putLong("total_usage", 0L).apply()
            binding.tvTotalUsage.text = "الاستهلاك التراكمي: 0 B"
            Toast.makeText(this, "تم تصفير العداد التراكمي", Toast.LENGTH_SHORT).show()
        }

        binding.switchAutoReconnect.setOnCheckedChangeListener { _, _ -> savePreferences() }
    }

    private fun prepareAndStartVpn() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnPermissionLauncher.launch(prep)
        } else {
            startVpnService()
        }
    }

    private fun startVpnService() {
        val proxy = selectedProxy ?: return
        savePreferences()
        ProxyVpnService.fallbackProxies.clear()
        ProxyVpnService.fallbackProxies.addAll(allProxies)

        val selectedPkgs = ArrayList(installedApps.filter { it.isSelected }.map { it.packageName })
        val intent = Intent(this, ProxyVpnService::class.java).apply {
            action = ProxyVpnService.ACTION_START
            putExtra(ProxyVpnService.EXTRA_HOST, proxy.host)
            putExtra(ProxyVpnService.EXTRA_PORT, proxy.port)
            putExtra(ProxyVpnService.EXTRA_TYPE, proxy.type.name)
            putExtra(ProxyVpnService.EXTRA_USER, proxy.username)
            putExtra(ProxyVpnService.EXTRA_PASS, proxy.password)
            putExtra(ProxyVpnService.EXTRA_APP_MODE, appMode)
            putStringArrayListExtra(ProxyVpnService.EXTRA_APPS, selectedPkgs)
            putExtra(ProxyVpnService.EXTRA_DNS, selectedDns)
            putExtra(ProxyVpnService.EXTRA_MTU, selectedMtu)
            putExtra(ProxyVpnService.EXTRA_ADBLOCK, binding.switchAdBlock.isChecked)
            putExtra(ProxyVpnService.EXTRA_KILLSWITCH, binding.switchKillSwitch.isChecked)
            putExtra(ProxyVpnService.EXTRA_FAILOVER, binding.switchAutoFailover.isChecked)
            putExtra(ProxyVpnService.EXTRA_AUTOROTATE, binding.switchAutoRotate.isChecked)
            putExtra(ProxyVpnService.EXTRA_LANBYPASS, binding.switchLanBypass.isChecked)
            putStringArrayListExtra(ProxyVpnService.EXTRA_BLOCKED_DOMAINS, ArrayList(blockedDomains))
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateConnectionUi(
        running: Boolean,
        tx: Long,
        rx: Long,
        blk: Long,
        txSpd: Long,
        rxSpd: Long,
        sec: Long,
        active: ProxyServer?
    ) {
        if (active != null) {
            binding.tvActiveProxyInfo.text = "البروكسي: ${active.countryFlag} ${active.address} (${active.type.name})"
        }
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        binding.tvSessionTimer.text = String.format("%02d:%02d:%02d", h, m, s)

        if (running) {
            binding.tvConnectionStatus.text = getString(R.string.status_connected)
            binding.tvTopStatusBadge.text = "متصل"
            binding.tvTopStatusBadge.setTextColor(Color.parseColor("#10B981"))
            binding.ivShieldBig.setColorFilter(Color.parseColor("#10B981"))
            binding.btnToggleVpn.text = getString(R.string.btn_disconnect)
            binding.btnToggleVpn.setBackgroundColor(Color.parseColor("#F43F5E"))
        } else {
            binding.tvConnectionStatus.text = getString(R.string.status_disconnected)
            binding.tvTopStatusBadge.text = "غير متصل"
            binding.tvTopStatusBadge.setTextColor(Color.parseColor("#94A3B8"))
            binding.ivShieldBig.setColorFilter(Color.parseColor("#94A3B8"))
            binding.btnToggleVpn.text = getString(R.string.btn_connect)
            binding.btnToggleVpn.setBackgroundColor(Color.parseColor("#06B6D4"))
        }
        binding.tvLiveSpeed.text = "↑ ${txSpd / 1024} KB/s   |   ↓ ${rxSpd / 1024} KB/s"
        binding.tvTrafficStats.text = "المرسل: ${formatBytes(tx)} | المستقبل: ${formatBytes(rx)} | المحجوب: $blk"
        binding.tvTotalUsage.text = "الاستهلاك التراكمي: ${formatBytes(baseTotalUsage + tx + rx)}"
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }

    private fun setupProxiesTab() {
        proxyAdapter = ProxyAdapter(
            onSelect = { proxy ->
                selectedProxy = proxy
                binding.tvActiveProxyInfo.text = "البروكسي: ${proxy.countryFlag} ${proxy.address} (${proxy.type.name})"
                Toast.makeText(this, "تم اختيار ${proxy.address}", Toast.LENGTH_SHORT).show()
            },
            onFavoriteToggle = { proxy ->
                if (proxy.isFavorite) favoriteKeys.add(proxy.uniqueKey) else favoriteKeys.remove(proxy.uniqueKey)
                savePreferences()
            },
            onCopyProxy = { proxy ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("proxy", "${proxy.type.name}://${proxy.address}"))
                Toast.makeText(this, "تم نسخ ${proxy.address}", Toast.LENGTH_SHORT).show()
            }
        )
        binding.rvProxies.layoutManager = LinearLayoutManager(this)
        binding.rvProxies.adapter = proxyAdapter

        binding.chipGroupProxyFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            currentFilterType = when (checkedIds.firstOrNull()) {
                R.id.chipFav -> "FAV"
                R.id.chipSocks5 -> "SOCKS5"
                R.id.chipSocks4 -> "SOCKS4"
                R.id.chipSocks4a -> "SOCKS4A"
                R.id.chipHttp -> "HTTP"
                R.id.chipHttps -> "HTTPS"
                R.id.chipSsl -> "SSL_TUNNEL"
                else -> "ALL"
            }
            applyProxyFilter()
        }

        binding.btnFetchProxies.setOnClickListener {
            binding.progressProxies.visibility = View.VISIBLE
            binding.btnFetchProxies.isEnabled = false
            binding.tvProxySearchStatus.text = "جاري البحث واختبار التمرير الفعلي للإنترنت..."

            lifecycleScope.launch {
                val live = ProxyFetcher.fetchAndTestLiveProxies()
                live.forEach { it.isFavorite = favoriteKeys.contains(it.uniqueKey) }
                allProxies.clear()
                allProxies.addAll(live)
                ProxyVpnService.fallbackProxies.clear()
                ProxyVpnService.fallbackProxies.addAll(live)
                applyProxyFilter()
                binding.progressProxies.visibility = View.GONE
                binding.btnFetchProxies.isEnabled = true
                binding.tvProxySearchStatus.text = "تم العثور على ${live.size} بروكسي فعّال يمرر الإنترنت"
            }
        }

        binding.btnImportFromUrl.setOnClickListener { showImportFromUrlDialog() }
        binding.btnAddCustomProxy.setOnClickListener { showAddCustomProxyDialog() }
        binding.btnImportExportProxies.setOnClickListener { showImportExportDialog() }
    }

    private fun showImportFromUrlDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val etUrl = EditText(this).apply { hint = "https://example.com/proxies.txt" }
        val rgType = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbSocks5 = RadioButton(this).apply { text = "SOCKS5"; isChecked = true }
        val rbHttp = RadioButton(this).apply { text = "HTTP" }
        rgType.addView(rbSocks5); rgType.addView(rbHttp)
        container.addView(etUrl); container.addView(rgType)

        AlertDialog.Builder(this)
            .setTitle("جلب وفحص من رابط خارجي")
            .setView(container)
            .setPositiveButton("جلب وفحص") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.startsWith("http")) {
                    val t = if (rbSocks5.isChecked) ProxyType.SOCKS5 else ProxyType.HTTP
                    binding.progressProxies.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        val list = ProxyFetcher.fetchFromCustomUrl(url, t)
                        allProxies.addAll(0, list)
                        applyProxyFilter()
                        binding.progressProxies.visibility = View.GONE
                        Toast.makeText(this@MainActivity, "تم جلب ${list.size} بروكسي فعّال من الرابط", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun applyProxyFilter() {
        val filtered = when (currentFilterType) {
            "FAV" -> allProxies.filter { it.isFavorite }
            "SOCKS5" -> allProxies.filter { it.type == ProxyType.SOCKS5 }
            "SOCKS4" -> allProxies.filter { it.type == ProxyType.SOCKS4 }
            "SOCKS4A" -> allProxies.filter { it.type == ProxyType.SOCKS4A }
            "HTTP" -> allProxies.filter { it.type == ProxyType.HTTP }
            "HTTPS" -> allProxies.filter { it.type == ProxyType.HTTPS }
            "SSL_TUNNEL" -> allProxies.filter { it.type == ProxyType.SSL_TUNNEL }
            else -> allProxies
        }
        proxyAdapter.submitList(filtered, selectedProxy)
    }

    private fun showAddCustomProxyDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val etHost = EditText(this).apply { hint = "IP / Host" }
        val etPort = EditText(this).apply {
            hint = "Port"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etUser = EditText(this).apply { hint = "اسم المستخدم (اختياري)" }
        val etPass = EditText(this).apply { hint = "كلمة المرور (اختياري)" }
        val rgType = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbSocks5 = RadioButton(this).apply { text = "SOCKS5"; isChecked = true }
        val rbSocks4 = RadioButton(this).apply { text = "SOCKS4" }
        val rbHttp = RadioButton(this).apply { text = "HTTP" }
        val rbHttps = RadioButton(this).apply { text = "HTTPS" }
        rgType.addView(rbSocks5); rgType.addView(rbSocks4); rgType.addView(rbHttp); rgType.addView(rbHttps)
        container.addView(etHost); container.addView(etPort); container.addView(etUser); container.addView(etPass); container.addView(rgType)

        AlertDialog.Builder(this)
            .setTitle("إضافة بروكسي خاص/يدوي")
            .setView(container)
            .setPositiveButton("إضافة") { _, _ ->
                val host = etHost.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull()
                if (host.isNotEmpty() && port != null && port in 1..65535) {
                    val type = when {
                        rbSocks5.isChecked -> ProxyType.SOCKS5
                        rbSocks4.isChecked -> ProxyType.SOCKS4
                        rbHttps.isChecked -> ProxyType.HTTPS
                        else -> ProxyType.HTTP
                    }
                    val custom = ProxyServer(
                        host, port, type,
                        username = etUser.text.toString().trim().ifEmpty { null },
                        password = etPass.text.toString().ifEmpty { null }
                    )
                    allProxies.add(0, custom)
                    selectedProxy = custom
                    applyProxyFilter()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showImportExportDialog() {
        val et = EditText(this).apply {
            hint = "الصق قائمة ip:port (سطر لكل بروكسي)"
            minLines = 5
            setText(allProxies.take(30).joinToString("\n") { "${it.type.name}://${it.address}" })
        }
        AlertDialog.Builder(this)
            .setTitle("استيراد / تصدير البروكسيات")
            .setView(et)
            .setPositiveButton("استيراد القائمة") { _, _ ->
                val lines = et.text.toString().lines()
                var added = 0
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    val type = when {
                        line.startsWith("SOCKS5://", true) -> ProxyType.SOCKS5
                        line.startsWith("SOCKS4://", true) -> ProxyType.SOCKS4
                        line.startsWith("HTTPS://", true) -> ProxyType.HTTPS
                        else -> ProxyType.HTTP
                    }
                    val clean = line.substringAfter("://")
                    val parts = clean.split(":")
                    if (parts.size == 2) {
                        val p = parts[1].toIntOrNull()
                        if (p != null && p in 1..65535) {
                            allProxies.add(0, ProxyServer(parts[0], p, type))
                            added++
                        }
                    }
                }
                applyProxyFilter()
                Toast.makeText(this, "تم استيراد $added بروكسي", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("نسخ للحافظة") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("proxies", et.text.toString()))
                Toast.makeText(this, "تم النسخ", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun setupAppsTab() {
        appAdapter = AppAdapter { updateAppSummary() }
        binding.rvApps.layoutManager = LinearLayoutManager(this)
        binding.rvApps.adapter = appAdapter

        binding.rgAppMode.setOnCheckedChangeListener { _, checkedId ->
            appMode = when (checkedId) {
                R.id.rbAppWhitelist -> 1
                R.id.rbAppBlacklist -> 2
                else -> 0
            }
            updateAppSummary()
        }

        binding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                appAdapter.filter(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnSelectAllApps.setOnClickListener {
            installedApps.forEach { it.isSelected = true }
            appAdapter.notifyDataSetChanged()
            updateAppSummary()
        }

        binding.btnClearAllApps.setOnClickListener {
            installedApps.forEach { it.isSelected = false }
            appAdapter.notifyDataSetChanged()
            updateAppSummary()
        }
    }

    private fun setupToolsTab() {
        binding.btnSelectDns.setOnClickListener {
            val options = arrayOf("1.1.1.1 (Cloudflare)", "8.8.8.8 (Google)", "9.9.9.9 (Quad9)", "94.140.14.14 (AdGuard)")
            val values = arrayOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "94.140.14.14")
            AlertDialog.Builder(this)
                .setTitle("اختر مزود DNS")
                .setItems(options) { _, which ->
                    selectedDns = values[which]
                    binding.btnSelectDns.text = "DNS: $selectedDns"
                    savePreferences()
                }
                .show()
        }

        binding.btnSelectMtu.setOnClickListener {
            val options = arrayOf("1500 (قياسي)", "1400 (متوازن)", "1280 (للشبكات الضعيفة)")
            val values = intArrayOf(1500, 1400, 1280)
            AlertDialog.Builder(this)
                .setTitle("اختر حجم MTU")
                .setItems(options) { _, which ->
                    selectedMtu = values[which]
                    binding.btnSelectMtu.text = "MTU: $selectedMtu"
                    savePreferences()
                }
                .show()
        }

        binding.btnProfiles.setOnClickListener {
            val profiles = arrayOf("بروفايل التصفح السريع (AdBlock + Cloudflare)", "بروفايل الألعاب (أقل Ping + بدون تدوير)", "بروفايل الخصوصية القصوى (KillSwitch + تدوير)")
            AlertDialog.Builder(this)
                .setTitle("تطبيق بروفايل جاهز")
                .setItems(profiles) { _, which ->
                    when (which) {
                        0 -> {
                            binding.switchAdBlock.isChecked = true
                            binding.switchAutoFailover.isChecked = true
                            binding.switchAutoRotate.isChecked = false
                            selectedDns = "1.1.1.1"
                        }
                        1 -> {
                            binding.switchAdBlock.isChecked = false
                            binding.switchAutoRotate.isChecked = false
                            binding.switchKillSwitch.isChecked = false
                            selectedDns = "8.8.8.8"
                        }
                        2 -> {
                            binding.switchAdBlock.isChecked = true
                            binding.switchKillSwitch.isChecked = true
                            binding.switchAutoRotate.isChecked = true
                            selectedDns = "9.9.9.9"
                        }
                    }
                    binding.btnSelectDns.text = "DNS: $selectedDns"
                    savePreferences()
                    Toast.makeText(this, "تم تطبيق البروفايل", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        binding.btnDomainRules.setOnClickListener {
            val et = EditText(this).apply {
                hint = "أدخل النطاقات المحظورة (سطر لكل نطاق)"
                minLines = 4
                setText(blockedDomains.joinToString("\n"))
            }
            AlertDialog.Builder(this)
                .setTitle("قواعد حظر النطاقات")
                .setView(et)
                .setPositiveButton("حفظ") { _, _ ->
                    blockedDomains.clear()
                    blockedDomains.addAll(et.text.toString().lines().map { it.trim().lowercase() }.filter { it.isNotEmpty() })
                    Toast.makeText(this, "تم حفظ ${blockedDomains.size} نطاق", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }

        binding.etSearchLogs.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refreshTrafficLogs() }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnExportLogs.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("logs", binding.tvTrafficLogs.text))
            Toast.makeText(this, "تم نسخ السجل للحافظة", Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            ProxyVpnService.recentLogs.clear()
            refreshTrafficLogs()
        }
    }

    private fun refreshTrafficLogs() {
        val q = binding.etSearchLogs.text?.toString()?.trim()?.lowercase() ?: ""
        val logs = ProxyVpnService.recentLogs.reversed().filter { q.isEmpty() || it.lowercase().contains(q) }
        binding.tvTrafficLogs.text = if (logs.isEmpty()) "لا توجد اتصالات مطابقة..." else logs.joinToString("\n")
    }

    private fun loadInstalledApps() {
        lifecycleScope.launch(Dispatchers.IO) {
            val pm = packageManager
            val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val apps = packages
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null && it.packageName != packageName }
                .map {
                    AppInfo(it.packageName, pm.getApplicationLabel(it).toString(), pm.getApplicationIcon(it))
                }
                .sortedBy { it.appName.lowercase() }

            withContext(Dispatchers.Main) {
                installedApps.clear()
                installedApps.addAll(apps)
                appAdapter.submitApps(installedApps)
                updateAppSummary()
            }
        }
    }

    private fun updateAppSummary() {
        val count = installedApps.count { it.isSelected }
        binding.tvSelectedAppsCount.text = "المحدد: $count تطبيق"
    }
}
