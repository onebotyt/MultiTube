package com.antigravity.multitube

import android.Manifest
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var store: InstanceStore
    private lateinit var prefs: AppPrefs
    private lateinit var instances: MutableList<InstanceConfig>

    private lateinit var tvStatusSubtitle: TextView
    private lateinit var btnAddInstance: TextView
    private lateinit var btnToggleLayout: ImageButton
    private lateinit var btnInfo: ImageButton
    private lateinit var chipUpdate: TextView
    private lateinit var chipKeepAlive: TextView
    private lateinit var chipPlayAll: TextView
    private lateinit var chipPauseAll: TextView
    private lateinit var chipMuteAll: TextView
    private lateinit var chipSize: TextView
    private lateinit var focusBar: LinearLayout
    private lateinit var tvFocusLabel: TextView
    private lateinit var btnExitFocus: TextView
    private lateinit var instancesContainer: InstanceGridLayout
    private lateinit var emptyState: LinearLayout

    private val holders = LinkedHashMap<String, CardHolder>()
    private var focusedInstanceId: String? = null
    private var allMuted = false
    private var pendingUpdate: UpdateInfo? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val ramUpdater = object : Runnable {
        override fun run() {
            updateStatusBar()
            uiHandler.postDelayed(this, 3000L)
        }
    }

    private val serviceStoppedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == KeepAliveService.ACTION_SERVICE_STOPPED) {
                prefs = prefs.copy(backgroundKeepAlive = false)
                store.savePrefs(prefs)
                applyKeepAliveToAll()
                updateControlChips()
                Toast.makeText(
                    this@MainActivity,
                    "Background keep-alive stopped",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        syncForegroundService()
    }

    private data class CardHolder(
        val id: String,
        val root: View,
        val colorDot: View,
        val tvName: TextView,
        val tvBadge: TextView,
        val btnBack: ImageButton,
        val btnMute: ImageButton,
        val btnFocus: ImageButton,
        val btnSleep: ImageButton,
        val progressBar: ProgressBar,
        val webHost: FrameLayout,
        val sleepOverlay: View,
        val btnWake: TextView,
        var webView: KeepAliveWebView? = null
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        store = InstanceStore(this)
        prefs = store.loadPrefs()
        instances = store.loadInstances()

        bindViews()
        bindToolbarActions()

        instancesContainer.headerFooterOverheadPx = dp(75)
        instancesContainer.itemGapPx = dp(8)

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            AppDiagnostics.log("CRASH", "${thread.name}: ${throwable.javaClass.simpleName}: ${throwable.message}")
            prevHandler?.uncaughtException(thread, throwable)
        }

        ContextCompat.registerReceiver(
            this,
            serviceStoppedReceiver,
            IntentFilter(KeepAliveService.ACTION_SERVICE_STOPPED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        requestNotificationPermissionIfNeeded()

        // Create live card holders for saved instances (permanently attached once!)
        for (config in instances) {
            val holder = createCardHolder(config)
            holders[config.id] = holder
            instancesContainer.addView(holder.root)
        }

        rebuildLayout()
        updateControlChips()
        syncForegroundService()
        uiHandler.post(ramUpdater)

        // Check GitHub Releases silently on launch so updates show inside the app
        uiHandler.postDelayed({
            AppUpdater.checkForUpdate(this, silent = true) { update ->
                pendingUpdate = update
                chipUpdate.text = "⬆ Update v${update.versionName}"
                chipUpdate.visibility = View.VISIBLE
            }
        }, 1500L)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            AppDiagnostics.log("MEM", "Low memory trim level=$level")
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            holders.values.forEach { holder ->
                try {
                    holder.webView?.clearCache(false)
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Intentionally do NOT call webView.onPause() or webView.pauseTimers()
        // when backgroundKeepAlive is enabled so videos keep playing smoothly.
        if (!prefs.backgroundKeepAlive) {
            holders.values.forEach { it.webView?.onPause() }
        }
    }

    override fun onResume() {
        super.onResume()
        holders.values.forEach { it.webView?.onResume() }
        updateStatusBar()
        syncForegroundService()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(ramUpdater)
        try {
            unregisterReceiver(serviceStoppedReceiver)
        } catch (_: Exception) {
        }
        holders.values.forEach { holder ->
            holder.webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            }
            holder.webView = null
        }
        holders.clear()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (focusedInstanceId != null) {
            focusedInstanceId = null
            rebuildLayout()
            return
        }
        if (prefs.backgroundKeepAlive && activeInstanceCount() > 0) {
            // Move task to background instead of killing active instances
            moveTaskToBack(true)
            Toast.makeText(
                this,
                "Running in background. Use notification Stop to end.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun bindViews() {
        tvStatusSubtitle = findViewById(R.id.tvStatusSubtitle)
        btnAddInstance = findViewById(R.id.btnAddInstance)
        btnToggleLayout = findViewById(R.id.btnToggleLayout)
        btnInfo = findViewById(R.id.btnInfo)
        chipUpdate = findViewById(R.id.chipUpdate)
        chipKeepAlive = findViewById(R.id.chipKeepAlive)
        chipPlayAll = findViewById(R.id.chipPlayAll)
        chipPauseAll = findViewById(R.id.chipPauseAll)
        chipMuteAll = findViewById(R.id.chipMuteAll)
        chipSize = findViewById(R.id.chipSize)
        focusBar = findViewById(R.id.focusBar)
        tvFocusLabel = findViewById(R.id.tvFocusLabel)
        btnExitFocus = findViewById(R.id.btnExitFocus)
        instancesContainer = findViewById(R.id.instancesContainer)
        emptyState = findViewById(R.id.emptyState)
    }

    private fun bindToolbarActions() {
        btnAddInstance.setOnClickListener { showAddInstanceDialog() }

        btnToggleLayout.setOnClickListener {
            prefs = prefs.copy(gridMode = !prefs.gridMode)
            store.savePrefs(prefs)
            focusedInstanceId = null
            rebuildLayout()
            updateControlChips()
        }

        btnInfo.setOnClickListener { showTipsDialog() }

        chipUpdate.setOnClickListener {
            val update = pendingUpdate
            if (update != null) {
                AppUpdater.showUpdateDialog(this, update)
            } else {
                AppUpdater.checkForUpdate(this, silent = false) { found ->
                    pendingUpdate = found
                    chipUpdate.text = "⬆ Update v${found.versionName}"
                    chipUpdate.visibility = View.VISIBLE
                }
            }
        }

        chipKeepAlive.setOnClickListener {
            prefs = prefs.copy(backgroundKeepAlive = !prefs.backgroundKeepAlive)
            store.savePrefs(prefs)
            applyKeepAliveToAll()
            updateControlChips()
            syncForegroundService()
        }

        chipPlayAll.setOnClickListener {
            holders.values.forEach { it.webView?.playMedia() }
            Toast.makeText(this, "Sent Play to active instances", Toast.LENGTH_SHORT).show()
        }

        chipPauseAll.setOnClickListener {
            holders.values.forEach { it.webView?.pauseMedia() }
            Toast.makeText(this, "Paused active instances", Toast.LENGTH_SHORT).show()
        }

        chipMuteAll.setOnClickListener {
            allMuted = !allMuted
            for (i in instances.indices) {
                val updated = instances[i].copy(muted = allMuted)
                instances[i] = updated
                holders[updated.id]?.let { holder ->
                    holder.webView?.applyMuteState(allMuted)
                    updateCardHeader(holder, updated)
                }
            }
            store.saveInstances(instances)
            updateControlChips()
        }

        chipSize.setOnClickListener {
            val nextHeight = when (prefs.cardHeightDp) {
                230 -> 340
                340 -> 460
                460 -> 560
                else -> 230
            }
            prefs = prefs.copy(cardHeightDp = nextHeight)
            store.savePrefs(prefs)
            updateControlChips()
            updateAllWebHostHeights()
        }

        btnExitFocus.setOnClickListener {
            focusedInstanceId = null
            rebuildLayout()
        }
    }

    private fun showAddInstanceDialog() {
        val nextNum = generateNextDisplayNumber()
        val inputUrl = EditText(this).apply {
            hint = "Optional YouTube link (default: m.youtube.com)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
        }
        val inputName = EditText(this).apply {
            hint = "Instance name"
            setText("YouTube #$nextNum")
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(10), pad, 0)
            addView(inputName)
            addView(inputUrl)
        }

        AlertDialog.Builder(this)
            .setTitle("Create YouTube Instance")
            .setView(box)
            .setPositiveButton("Create") { _, _ ->
                val rawName = inputName.text.toString().trim().ifEmpty { "YouTube #$nextNum" }
                val rawUrl = inputUrl.text.toString().trim()
                val normalized = KeepAliveWebView.normalizeUrl(rawUrl)
                val newId = System.currentTimeMillis().toString(36)
                val newConfig = InstanceConfig(
                    id = newId,
                    name = rawName,
                    url = normalized,
                    muted = activeInstanceCount() > 0, // Default extra slots muted so audio doesn't clash
                    sleeping = false,
                    colorHex = InstanceStore.accentColorFor(instances.size)
                )
                instances.add(newConfig)
                store.saveInstances(instances)
                val newHolder = createCardHolder(newConfig)
                holders[newConfig.id] = newHolder
                instancesContainer.addView(newHolder.root)
                focusedInstanceId = null
                rebuildLayout()
                syncForegroundService()
                warnIfHighMemory()
            }
            .setNeutralButton("Create 2") { _, _ ->
                val baseIdx = instances.size
                repeat(2) { offset ->
                    val n = generateNextDisplayNumber()
                    val cfg = InstanceConfig(
                        id = "${System.currentTimeMillis().toString(36)}_$offset",
                        name = "YouTube #$n",
                        url = InstanceConfig.DEFAULT_YOUTUBE_URL,
                        muted = activeInstanceCount() > 0 || offset > 0,
                        sleeping = false,
                        colorHex = InstanceStore.accentColorFor(baseIdx + offset)
                    )
                    instances.add(cfg)
                    val newHolder = createCardHolder(cfg)
                    holders[cfg.id] = newHolder
                    instancesContainer.addView(newHolder.root)
                }
                store.saveInstances(instances)
                focusedInstanceId = null
                rebuildLayout()
                syncForegroundService()
                warnIfHighMemory()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createCardHolder(config: InstanceConfig): CardHolder {
        val view = LayoutInflater.from(this).inflate(R.layout.item_instance_card, null, false)
        val holder = CardHolder(
            id = config.id,
            root = view,
            colorDot = view.findViewById(R.id.colorDot),
            tvName = view.findViewById(R.id.tvInstanceName),
            tvBadge = view.findViewById(R.id.tvInstanceBadge),
            btnBack = view.findViewById(R.id.btnBack),
            btnMute = view.findViewById(R.id.btnMute),
            btnFocus = view.findViewById(R.id.btnFocus),
            btnSleep = view.findViewById(R.id.btnSleep),
            progressBar = view.findViewById(R.id.progressBar),
            webHost = view.findViewById(R.id.webHost),
            sleepOverlay = view.findViewById(R.id.sleepOverlay),
            btnWake = view.findViewById(R.id.btnWake)
        )

        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(config.colorHex)
        }
        holder.colorDot.background = dotBg

        val titleArea = view.findViewById<View>(R.id.titleArea)
        val btnUrl = view.findViewById<ImageButton>(R.id.btnUrl)
        val btnReload = view.findViewById<ImageButton>(R.id.btnReload)
        val btnClose = view.findViewById<ImageButton>(R.id.btnClose)

        titleArea.setOnClickListener { showRenameDialog(config.id) }

        holder.btnBack.setOnClickListener {
            val wv = holder.webView ?: return@setOnClickListener
            if (wv.canGoBack()) {
                wv.goBack()
            }
        }

        holder.btnMute.setOnClickListener {
            val current = findInstance(config.id) ?: return@setOnClickListener
            val updated = current.copy(muted = !current.muted)
            replaceInstance(updated)
            holder.webView?.applyMuteState(updated.muted)
            updateCardHeader(holder, updated)
        }

        btnUrl.setOnClickListener { showUrlDialog(config.id) }

        btnReload.setOnClickListener {
            val current = findInstance(config.id) ?: return@setOnClickListener
            if (current.sleeping) {
                wakeInstance(config.id)
            } else {
                holder.webView?.reload()
            }
        }

        holder.btnFocus.setOnClickListener {
            focusedInstanceId = if (focusedInstanceId == config.id) null else config.id
            rebuildLayout()
        }

        holder.btnSleep.setOnClickListener {
            val current = findInstance(config.id) ?: return@setOnClickListener
            if (current.sleeping) {
                wakeInstance(config.id)
            } else {
                sleepInstance(config.id)
            }
        }

        holder.btnWake.setOnClickListener { wakeInstance(config.id) }

        btnClose.setOnClickListener { confirmDeleteInstance(config.id) }

        if (!config.sleeping) {
            attachWebView(holder, config)
        } else {
            holder.sleepOverlay.visibility = View.VISIBLE
        }
        updateCardHeader(holder, config)
        return holder
    }

    private fun attachWebView(holder: CardHolder, config: InstanceConfig) {
        if (holder.webView != null) return
        val wv = KeepAliveWebView(
            context = this,
            profileName = config.profileName,
            keepAliveEnabled = prefs.backgroundKeepAlive,
            isInstanceMuted = config.muted,
            onUrlChanged = { newUrl ->
                runOnUiThread {
                    val current = findInstance(config.id) ?: return@runOnUiThread
                    if (newUrl.startsWith("http") && current.url != newUrl) {
                        replaceInstance(current.copy(url = newUrl))
                    }
                }
            },
            onLoadingChanged = { loading ->
                runOnUiThread {
                    holder.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
                }
            },
            onHistoryChanged = { canGoBack ->
                runOnUiThread {
                    updateBackButton(holder, canGoBack)
                }
            },
            onRendererGone = { didCrash ->
                runOnUiThread {
                    val reason = if (didCrash) "crashed" else "stopped (low RAM)"
                    val current = findInstance(config.id) ?: return@runOnUiThread
                    holder.webView?.let { wv ->
                        try {
                            holder.webHost.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    holder.webView = null
                    holder.progressBar.visibility = View.GONE
                    holder.sleepOverlay.visibility = View.VISIBLE
                    val updated = current.copy(sleeping = true)
                    replaceInstance(updated)
                    updateCardHeader(holder, updated)
                    syncForegroundService()
                    updateStatusBar()
                    Toast.makeText(
                        this,
                        "${current.name} $reason — tap Wake Up to reload.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
        holder.webView = wv
        holder.sleepOverlay.visibility = View.GONE
        holder.webHost.addView(
            wv,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        wv.loadSafeUrl(config.url)
        updateCardHeader(holder, config)
    }

    private fun sleepInstance(id: String) {
        val current = findInstance(id) ?: return
        val holder = holders[id] ?: return
        holder.webView?.let { wv ->
            wv.pauseMedia()
            wv.stopLoading()
            holder.webHost.removeView(wv)
            wv.destroy()
        }
        holder.webView = null
        holder.progressBar.visibility = View.GONE
        holder.sleepOverlay.visibility = View.VISIBLE
        val updated = current.copy(sleeping = true)
        replaceInstance(updated)
        updateCardHeader(holder, updated)
        syncForegroundService()
        updateStatusBar()
    }

    private fun wakeInstance(id: String) {
        val current = findInstance(id) ?: return
        val holder = holders[id] ?: return
        val updated = current.copy(sleeping = false)
        replaceInstance(updated)
        attachWebView(holder, updated)
        updateCardHeader(holder, updated)
        syncForegroundService()
        updateStatusBar()
        warnIfHighMemory()
    }

    private fun confirmDeleteInstance(id: String) {
        val current = findInstance(id) ?: return
        AlertDialog.Builder(this)
            .setTitle("Remove ${current.name}?")
            .setMessage("This closes the player and clears its isolated profile data.")
            .setPositiveButton("Remove") { _, _ ->
                removeInstance(id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun removeInstance(id: String) {
        val config = findInstance(id) ?: return
        val holder = holders.remove(id)
        holder?.let {
            (it.root.parent as? ViewGroup)?.removeView(it.root)
            it.webView?.let { wv ->
                wv.pauseMedia()
                wv.stopLoading()
                it.webHost.removeView(wv)
                wv.destroy()
            }
            it.webView = null
        }
        instances.removeAll { it.id == id }
        store.saveInstances(instances)
        if (focusedInstanceId == id) focusedInstanceId = null

        // Delete isolated profile cleanly on next main loop turn after WebView destruction
        uiHandler.post {
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    ProfileStore.getInstance().deleteProfile(config.profileName)
                }
            } catch (_: Exception) {
            }
        }

        rebuildLayout()
        syncForegroundService()
    }

    private fun showRenameDialog(id: String) {
        val current = findInstance(id) ?: return
        val input = EditText(this).apply {
            setText(current.name)
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        }
        val box = FrameLayout(this).apply {
            val pad = dp(20)
            setPadding(pad, dp(10), pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Rename Instance")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim().ifEmpty { current.name }
                val updated = current.copy(name = newName)
                replaceInstance(updated)
                holders[id]?.let { updateCardHeader(it, updated) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showUrlDialog(id: String) {
        val current = findInstance(id) ?: return
        val input = EditText(this).apply {
            setText(current.url)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSelection(text.length)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
        }
        val box = FrameLayout(this).apply {
            val pad = dp(20)
            setPadding(pad, dp(10), pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Open URL in ${current.name}")
            .setView(box)
            .setPositiveButton("Load") { _, _ ->
                val normalized = KeepAliveWebView.normalizeUrl(input.text.toString())
                val updated = current.copy(url = normalized, sleeping = false)
                replaceInstance(updated)
                holders[id]?.let { holder ->
                    if (holder.webView == null) {
                        attachWebView(holder, updated)
                    } else {
                        holder.webView?.loadSafeUrl(normalized)
                    }
                    updateCardHeader(holder, updated)
                }
                syncForegroundService()
            }
            .setNeutralButton("YouTube Home") { _, _ ->
                val updated = current.copy(
                    url = InstanceConfig.DEFAULT_YOUTUBE_URL,
                    sleeping = false
                )
                replaceInstance(updated)
                holders[id]?.let { holder ->
                    if (holder.webView == null) {
                        attachWebView(holder, updated)
                    } else {
                        holder.webView?.loadSafeUrl(InstanceConfig.DEFAULT_YOUTUBE_URL)
                    }
                    updateCardHeader(holder, updated)
                }
                syncForegroundService()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTipsDialog() {
        val multiProfileSupported = try {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        } catch (_: Exception) {
            false
        }
        val profileStatus = if (multiProfileSupported) {
            "Supported ✓ (each slot has separate cookies & storage)"
        } else {
            "Not supported by this WebView build (update Android System WebView from Play Store)"
        }

        val versionName = AppUpdater.currentVersionName(this)
        val errCount = AppDiagnostics.count()
        val message = """
            Version: v$versionName (auto-updates via GitHub Releases)

            Isolated Multi-Profile:
            $profileStatus

            Vivo T3 Lite Setup (important):
            • Open App Info below → Battery → select "Unrestricted" so Funtouch OS 14 does not stop background playback.
            • On 4 GB / 6 GB RAM phones, keep 2–3 slots Awake and put extra slots to Sleep when unused.
            • For 144p quality, tap the gear icon inside each YouTube player → Quality → 144p.

            Multi-Video, Chat & Scrolling Tips:
            • Changing layout (List / Grid / Focus) or height keeps active videos attached without reloading.
            • Use "Height: Chat" (560dp) or Focus mode to view live stream comments/chat easily.
            • Scroll inside any container directly; drag on a card's top or bottom bar to scroll between containers.
            • Each new slot starts muted so sounds do not clash. Tap any card's speaker icon to unmute it.

            Diagnostics:
            • Local error log entries: $errCount (no network data sent)
        """.trimIndent()

        val logBtn = TextView(this).apply {
            text = "View Local Error Log ($errCount)"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_red))
            textSize = 13f
            setPadding(dp(24), dp(10), dp(24), dp(6))
        }
        val msgView = TextView(this).apply {
            text = message
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 13f
            setPadding(dp(24), dp(12), dp(24), dp(4))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(msgView)
            addView(logBtn)
        }
        val scroll = ScrollView(this).apply { addView(content) }

        val dialog = AlertDialog.Builder(this)
            .setTitle("MultiTube Tips & Setup")
            .setView(scroll)
            .setPositiveButton("Open App Info") { _, _ ->
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(intent)
            }
            .setNeutralButton("Check Update") { _, _ ->
                AppUpdater.checkForUpdate(this, silent = false) { found ->
                    pendingUpdate = found
                    chipUpdate.text = "⬆ Update v${found.versionName}"
                    chipUpdate.visibility = View.VISIBLE
                }
            }
            .setNegativeButton("Close", null)
            .create()

        logBtn.setOnClickListener {
            dialog.dismiss()
            showErrorLogDialog()
        }
        dialog.show()
    }

    private fun showErrorLogDialog() {
        val logText = AppDiagnostics.dumpText()
        val tv = TextView(this).apply {
            text = logText
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 11f
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }

        AlertDialog.Builder(this)
            .setTitle("Local Error Log")
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MultiTube Error Log", logText))
                Toast.makeText(this, "Copied error log", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear") { _, _ ->
                AppDiagnostics.clear()
                Toast.makeText(this, "Error log cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun rebuildLayout() {
        if (instances.isEmpty()) {
            emptyState.visibility = View.VISIBLE
            focusBar.visibility = View.GONE
            instancesContainer.focusedCard = null
            instancesContainer.requestLayout()
            updateStatusBar()
            return
        }
        emptyState.visibility = View.GONE

        val cardHeightPx = dp(
            if (prefs.gridMode) (prefs.cardHeightDp - 40).coerceAtLeast(220) else prefs.cardHeightDp
        )
        instancesContainer.gridMode = prefs.gridMode
        instancesContainer.cardHeightPx = cardHeightPx

        val focusedId = focusedInstanceId
        val focusedHolder = if (focusedId != null) holders[focusedId] else null
        if (focusedHolder != null) {
            focusBar.visibility = View.VISIBLE
            val cfg = findInstance(focusedId!!)
            tvFocusLabel.text = "Focused: ${cfg?.name ?: "Instance"} (others stay active)"
            instancesContainer.focusedCardHeightPx = getFocusedHeightPx()
            instancesContainer.focusedCard = focusedHolder.root
        } else {
            focusBar.visibility = View.GONE
            instancesContainer.focusedCard = null
        }

        // Only updates measured positions — zero removeView()/addView() so active WebViews keep playing!
        instancesContainer.requestLayout()
        updateStatusBar()
    }

    private fun updateAllWebHostHeights() {
        if (focusedInstanceId != null) return
        val cardHeightPx = dp(
            if (prefs.gridMode) (prefs.cardHeightDp - 40).coerceAtLeast(220) else prefs.cardHeightDp
        )
        instancesContainer.cardHeightPx = cardHeightPx
        instancesContainer.requestLayout()
    }

    private fun updateCardHeader(holder: CardHolder, config: InstanceConfig) {
        holder.tvName.text = config.name
        val isolated = holder.webView?.isProfileIsolated == true
        holder.tvBadge.text = when {
            config.sleeping -> "Sleeping • RAM saved"
            isolated -> "Isolated profile • ${config.profileName}"
            else -> "Active • Default profile"
        }
        holder.btnMute.setImageResource(
            if (config.muted) R.drawable.ic_volume_off else R.drawable.ic_volume_on
        )
        holder.btnSleep.alpha = if (config.sleeping) 1.0f else 0.75f
        holder.btnFocus.alpha = if (focusedInstanceId == config.id) 1.0f else 0.8f
        updateBackButton(holder, holder.webView?.canGoBack() == true)
    }

    private fun updateBackButton(holder: CardHolder, canGoBack: Boolean) {
        holder.btnBack.isEnabled = canGoBack
        holder.btnBack.alpha = if (canGoBack) 1.0f else 0.35f
    }

    private fun updateControlChips() {
        if (prefs.backgroundKeepAlive) {
            chipKeepAlive.text = "● Background: ON"
            chipKeepAlive.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
        } else {
            chipKeepAlive.text = "○ Background: OFF"
            chipKeepAlive.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
        btnToggleLayout.setImageResource(
            if (prefs.gridMode) R.drawable.ic_list else R.drawable.ic_grid
        )
        chipMuteAll.text = if (allMuted) "Unmute All" else "Mute All"
        chipSize.text = when (prefs.cardHeightDp) {
            230 -> "Height: Compact"
            460, 480 -> "Height: Tall"
            560 -> "Height: Chat"
            else -> "Height: Normal"
        }
    }

    private fun applyKeepAliveToAll() {
        holders.values.forEach { holder ->
            holder.webView?.applyKeepAliveState(prefs.backgroundKeepAlive)
        }
    }

    private fun updateStatusBar() {
        val active = activeInstanceCount()
        val total = instances.size
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        val usedGb = (mi.totalMem - mi.availMem) / (1024.0 * 1024.0 * 1024.0)
        tvStatusSubtitle.text = String.format(
            Locale.US,
            "%d/%d active  •  RAM %.1f/%.1f GB",
            active,
            total,
            usedGb,
            totalGb
        )
        tvStatusSubtitle.setTextColor(
            ContextCompat.getColor(
                this,
                if (mi.lowMemory) R.color.accent_amber else R.color.text_secondary
            )
        )
    }

    private fun warnIfHighMemory() {
        val active = activeInstanceCount()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val totalGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0)
        if (active >= 4 && totalGb <= 6.5) {
            Toast.makeText(
                this,
                "$active active slots running. Use Sleep (moon icon) on unused slots if phone slows down.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun syncForegroundService() {
        val active = activeInstanceCount()
        if (prefs.backgroundKeepAlive && active > 0) {
            KeepAliveService.startOrUpdate(this, active)
        } else {
            KeepAliveService.stop(this)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun activeInstanceCount(): Int = instances.count { !it.sleeping }

    private fun findInstance(id: String): InstanceConfig? = instances.firstOrNull { it.id == id }

    private fun replaceInstance(updated: InstanceConfig) {
        val idx = instances.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            instances[idx] = updated
            store.saveInstances(instances)
        }
    }

    private fun generateNextDisplayNumber(): Int {
        var n = instances.size + 1
        val existingNames = instances.map { it.name }.toSet()
        while (existingNames.contains("YouTube #$n")) {
            n++
        }
        return n
    }

    private fun getFocusedHeightPx(): Int {
        val screenH = resources.displayMetrics.heightPixels
        return (screenH - dp(228)).coerceAtLeast(dp(340))
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
