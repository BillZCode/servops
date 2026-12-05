package com.vpsops.console

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.animation.LayoutTransition
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    companion object {
        private const val REQ_PICK_KEY = 4001

        private const val DEFAULT_AUTH_URL = "https://auth.example.com/vps-ops-auth"

        // Mirrors the web console palette so both surfaces read as one product.
        private const val C_BG = 0xFF0B0C0E.toInt()
        private const val C_SURFACE = 0xFF121417.toInt()
        private const val C_SURFACE2 = 0xFF1A1D21.toInt()
        private const val C_BORDER = 0x16FFFFFF
        private const val C_BORDER_STRONG = 0x2BFFFFFF
        private const val C_TEXT = 0xFFF3F5F7.toInt()
        private const val C_MUTED = 0xFFA6ADB7.toInt()

        private const val C_BLUE = 0xFF338CED.toInt()
        private const val C_ORANGE = 0xFFE76624.toInt()
        private const val C_AQUA = 0xFF00A888.toInt()

        private const val C_GOOD = 0xFF0AAC23.toInt()
        private const val C_WARN = 0xFFFBB315.toInt()
        private const val C_SERIOUS = 0xFFF18A59.toInt()
        private const val C_CRIT = 0xFFDC3C3D.toInt()
    }

    private lateinit var store: HostStore
    private val ssh = SshEngine()
    private val agentEngine = AgentEngine(ssh)
    private val ui = Handler(Looper.getMainLooper())
    private val ansi = AnsiTerminalBuffer()

    private var hosts = mutableListOf<VpsHost>()
    private var tasks = mutableListOf<TaskPreset>()
    private var activeHostId: String? = null
    private var currentUser: UserSession? = null
    private var activeTab = 0 // 0=Telemetry, 1=SSH, 2=Tasks, 3=Agentic
    private var windowSec = 0 // 0=All, 60=1m, 300=5m
    private var pollMs = 2000L
    private var isPolling = false
    private var lastSnapshot: HostSnapshot? = null
    private var activeShell: SshEngine.InteractiveShell? = null
    private var stickyCtrl = false
    private var stickyAlt = false

    // Agentic state
    private var detectedAgents: List<DetectedVpsAgent> = emptyList()
    private var selectedVpsAgentIdx = 0
    private var agentScannedHostId: String? = null
    private var agentUseApiKeyOverride = false
    private var agentApiCfg = AgentApiConfig()
    private var pendingApproval: PendingApproval? = null

    private var keyInputTarget: EditText? = null

    // Root + Auth gate views
    private lateinit var authGateView: ScrollView
    private lateinit var appMainView: LinearLayout
    private var accountDlg: AlertDialog? = null
    private lateinit var gateStatusText: TextView
    private lateinit var gateStatusDot: View
    private var gateUrlEt: EditText? = null
    private val gateProbeRunnable = object : Runnable {
        override fun run() {
            probeGateAuth()
            if (authGateView.visibility == View.VISIBLE) ui.postDelayed(this, 5_000L)
        }
    }

    // Topbar views
    private lateinit var hostBtn: TextView
    private lateinit var hostMetaTv: TextView
    private lateinit var statusPill: TextView
    private lateinit var tabViews: List<TextView>

    // Containers
    private lateinit var telemetryPage: ScrollView
    private lateinit var sshPage: LinearLayout
    private lateinit var tasksPage: ScrollView
    private lateinit var agenticPage: ScrollView

    // Telemetry views
    private lateinit var errBanner: TextView
    private lateinit var windowPills: List<Pair<Int, TextView>>
    private lateinit var pollPills: List<Pair<Long, TextView>>
    private lateinit var kpiCpuVal: TextView
    private lateinit var kpiCpuSub: TextView
    private lateinit var kpiCpuBadge: TextView
    private lateinit var kpiMemVal: TextView
    private lateinit var kpiMemSub: TextView
    private lateinit var kpiMemBadge: TextView
    private lateinit var kpiLoadVal: TextView
    private lateinit var kpiLoadSub: TextView
    private lateinit var kpiLoadBadge: TextView
    private lateinit var kpiNetVal: TextView
    private lateinit var kpiNetSub: TextView
    private lateinit var kpiNetBadge: TextView
    private lateinit var chartCpu: TelemetryChartView
    private lateinit var chartMem: TelemetryChartView
    private lateinit var chartNet: TelemetryChartView
    private lateinit var diskBox: LinearLayout
    private lateinit var procBox: LinearLayout
    private lateinit var portBox: LinearLayout

    // SSH views
    private lateinit var sshBadge: TextView
    private lateinit var sshScroll: ScrollView
    private lateinit var sshOutputTv: TextView
    private lateinit var sshInputEt: EditText
    private lateinit var ctrlBtn: TextView
    private lateinit var altBtn: TextView

    // Tasks views
    private lateinit var taskCmdEt: EditText
    private lateinit var taskPresetsRow: LinearLayout
    private lateinit var taskExitTv: TextView
    private lateinit var taskOutTv: TextView
    private lateinit var taskHistBox: LinearLayout

    // Agentic views
    private lateinit var agSubChatBtn: TextView
    private lateinit var agSubAutoBtn: TextView
    private lateinit var agWorkspacePanel: LinearLayout
    private lateinit var agAutomationsPanel: LinearLayout
    private lateinit var agConnPill: TextView
    private lateinit var agConnDesc: TextView
    private lateinit var agVpsBar: LinearLayout
    private lateinit var agVpsSpinner: Spinner
    private lateinit var agApiKeyCard: LinearLayout
    private lateinit var agFallbackNotice: TextView
    private lateinit var agProvSpinner: Spinner
    private lateinit var agModelEt: EditText
    private lateinit var agKeyEt: EditText
    private lateinit var agBaseUrlEt: EditText
    private lateinit var agKeyStatusTv: TextView
    private lateinit var agRemoveKeyBtn: TextView
    private lateinit var agCwdEt: EditText
    private lateinit var agAutoExecCb: CheckBox
    private lateinit var agPromptEt: EditText
    private lateinit var agSendBtn: TextView
    private lateinit var agStopBtn: TextView
    private lateinit var agApprovalCard: LinearLayout
    private lateinit var agApprovalCmdTv: TextView
    private lateinit var agApprovalReasonTv: TextView
    private lateinit var agChatScroll: ScrollView
    private lateinit var agChatThread: LinearLayout
    private lateinit var agAutoListBox: LinearLayout
    private lateinit var agAutoLogsBox: LinearLayout

    private var agSubTab = 0 // 0=Agent Workspace (Codex), 1=Daily Automations
    private var chatItems = mutableListOf<AgentChatItem>()
    private var liveSteps = mutableListOf<AgentStep>()
    private var liveStreamText = ""
    private var liveStreamTv: TextView? = null
    private var agentCancelFlag = AtomicBoolean(false)
    private var agentRunning = false
    private val bgPool = Executors.newCachedThreadPool()
    @Volatile private var sshFlushScheduled = false
    private val sshFlushRunnable = Runnable {
        sshFlushScheduled = false
        sshOutputTv.text = ansi.snapshot()
        sshScroll.post { sshScroll.fullScroll(View.FOCUS_DOWN) }
    }
    private val automationUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderAutomationsList()
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (activeTab == 0 && pollMs > 0L) {
                pollOnce()
            }
            if (pollMs > 0L) {
                ui.postDelayed(this, pollMs)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun boxDrawable(fill: Int, stroke: Int = C_BORDER, radiusDp: Int = 6): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = HostStore(this)
        hosts = store.loadHosts()
        tasks = store.loadTasks()
        agentApiCfg = store.loadAgentConfig()
        currentUser = store.loadUserSession()
        activeHostId = hosts.firstOrNull()?.id

        buildUi()
        renderHostHeader()
        renderTaskPresets()
        renderTaskHistory()
        loadHostChat()
        renderAutomationsList()
        switchTab(0)

        val filter = IntentFilter(AutomationService.ACTION_AUTOMATION_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(automationUpdateReceiver, filter, RECEIVER_NOTED_OR_DEFAULT_NOT_EXPORTED())
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(automationUpdateReceiver, filter)
        }

        val savedSess = currentUser
        if (savedSess != null) {
            enterWorkspace(promptHostIfEmpty = true)
            val srvUrl = store.loadAuthServerUrl().ifBlank { DEFAULT_AUTH_URL }
            bgPool.execute {
                val verified = AuthClient.verifySession(srvUrl, savedSess.token)
                verified.onFailure { err ->
                    val msg = err.message.orEmpty()
                    if (msg.contains("Session expired") || msg.contains("Invalid") || msg.contains("HTTP 401")) {
                        ui.post {
                            Toast.makeText(this, "Sesi berakhir, silakan login ulang.", Toast.LENGTH_SHORT).show()
                            performLogout()
                        }
                    }
                }
            }
        } else {
            authGateView.visibility = View.VISIBLE
            appMainView.visibility = View.GONE
            animateFadeSlideIn(authGateView, 14f, 260L)
            startGateProbe()
        }
    }

    private fun enterWorkspace(promptHostIfEmpty: Boolean) {
        ui.removeCallbacks(gateProbeRunnable)
        authGateView.visibility = View.GONE
        appMainView.visibility = View.VISIBLE
        animateFadeSlideIn(appMainView, 10f, 240L)
        if (hosts.isEmpty() && promptHostIfEmpty) {
            showHostFormDialog(null)
        } else if (hosts.isNotEmpty()) {
            pollOnce()
        }
        restartPollTimer()
    }

    private fun performLogout() {
        val sess = currentUser
        val url = store.loadAuthServerUrl()
        if (sess != null && url.isNotBlank()) {
            bgPool.execute { AuthClient.logout(url, sess.token) }
        }
        store.clearUserSession()
        currentUser = null
        ui.removeCallbacks(pollRunnable)
        disconnectShell()
        appMainView.visibility = View.GONE
        authGateView.visibility = View.VISIBLE
        animateFadeSlideIn(authGateView, 12f, 220L)
        startGateProbe()
    }

    private fun startGateProbe() {
        ui.removeCallbacks(gateProbeRunnable)
        ui.post(gateProbeRunnable)
    }

    // Live check of the auth node on the VPS, shown on the gate. Repeats every 5 s
    // while the gate is open so the status reflects the node, not just page load.
    private fun probeGateAuth() {
        if (!::gateStatusText.isInitialized) return
        val typedUrl = gateUrlEt?.text?.toString()?.trim().orEmpty()
        val url = typedUrl.ifBlank {
            store.loadAuthServerUrl().ifBlank { DEFAULT_AUTH_URL }
        }
        gateStatusText.text = "Memeriksa…"
        gateStatusText.setTextColor(C_MUTED)
        gateStatusDot.background = dotDrawable(C_MUTED)
        bgPool.execute {
            val health = AuthClient.health(url)
            ui.post {
                if (authGateView.visibility != View.VISIBLE) return@post
                gateStatusText.text = if (health.online) "online · ${health.ms} ms" else "offline"
                gateStatusText.setTextColor(if (health.online) C_GOOD else C_CRIT)
                gateStatusDot.background = dotDrawable(if (health.online) C_GOOD else C_CRIT)
            }
        }
    }

    private fun dotDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun RECEIVER_NOTED_OR_DEFAULT_NOT_EXPORTED(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Context.RECEIVER_NOT_EXPORTED else 0

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(automationUpdateReceiver) }
        ui.removeCallbacksAndMessages(null)
        activeShell?.close()
    }

    private fun activeHost(): VpsHost? = hosts.firstOrNull { it.id == activeHostId }

    private fun buildUi() {
        val shell = FrameLayout(this).apply {
            setBackgroundColor(C_BG)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        authGateView = buildAuthGatePage()
        appMainView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val root = appMainView

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hostBtn = TextView(this).apply {
            text = "Add VPS ▾"
            setTextColor(C_TEXT)
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            background = boxDrawable(C_SURFACE2, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { showHostPickerDialog() }
        }
        statusPill = TextView(this).apply {
            text = "● Idle"
            setTextColor(C_MUTED)
            textSize = 11f
            background = boxDrawable(C_SURFACE2, C_BORDER, 99)
            setPadding(dp(9), dp(4), dp(9), dp(4))
        }
        val refreshBtn = TextView(this).apply {
            text = "Refresh"
            setTextColor(C_TEXT)
            textSize = 12f
            background = boxDrawable(C_SURFACE2, C_BORDER, 6)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { pollOnce() }
        }
        topRow.addView(hostBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        topRow.addView(statusPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(6)
        })
        topRow.addView(refreshBtn)

        hostMetaTv = TextView(this).apply {
            text = "Tap host selector above to add or choose a VPS"
            setTextColor(C_MUTED)
            setTypeface(Typeface.MONOSPACE)
            textSize = 11f
            setPadding(0, dp(5), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(topRow)
        topBar.addView(hostMetaTv)

        // Tab Strip
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(12), dp(2), dp(12), dp(8))
        }
        val tabNames = listOf("Telemetry", "SSH", "Tasks", "Agentic")
        tabViews = tabNames.mapIndexed { idx, label ->
            TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                setPadding(dp(6), dp(8), dp(6), dp(8))
                setOnClickListener { switchTab(idx) }
                tabRow.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < tabNames.lastIndex) marginEnd = dp(6)
                })
            }
        }

        val divider = View(this).apply { setBackgroundColor(C_BORDER) }

        root.addView(topBar)
        root.addView(tabRow)
        root.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        // Body Pages
        telemetryPage = buildTelemetryPage()
        sshPage = buildSshPage()
        tasksPage = buildTasksPage()
        agenticPage = buildAgenticPage()

        root.addView(telemetryPage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(sshPage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(tasksPage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(agenticPage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        shell.addView(appMainView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        shell.addView(authGateView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(shell)
    }

    private fun buildAuthGatePage(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(C_BG)
            isFillViewport = true
        }
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(30), dp(20), dp(28))
        }

        // Brand lockup + pitch, mirroring the web gate.
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brandRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            contentDescription = null
        }, LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) })
        brandRow.addView(makeLabel("VPS Ops", C_TEXT, 18f).apply { setTypeface(Typeface.DEFAULT_BOLD) })
        outer.addView(brandRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })

        outer.addView(makeLabel("INFRASTRUCTURE CONTROL PLANE", C_BLUE, 9.5f).apply {
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.12f
            background = boxDrawable(0x1A338CED, 0x40338CED, 4)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(18)
        })

        outer.addView(makeLabel("Semua server Anda, satu konsol.", C_TEXT, 26f).apply {
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        outer.addView(makeLabel("Pantau CPU, memori, disk, dan jaringan secara langsung. Buka sesi SSH penuh dari ponsel dan serahkan tugas rutin ke agen AI di tiap mesin.", C_MUTED, 12.5f).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1.1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // Auth node readout — same idea as the web gate's status strip.
        val readout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER, 8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val nodeCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        nodeCol.addView(makeLabel("AUTH NODE", C_MUTED, 9.5f).apply {
            setTypeface(Typeface.MONOSPACE)
            letterSpacing = 0.1f
        })
        nodeCol.addView(makeLabel("Self-hosted node", C_TEXT, 12f).apply { setTypeface(Typeface.MONOSPACE) })
        readout.addView(nodeCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        gateStatusDot = View(this)
        readout.addView(gateStatusDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
        gateStatusText = makeLabel("Memeriksa…", C_MUTED, 11f).apply { setTypeface(Typeface.MONOSPACE) }
        readout.addView(gateStatusText)
        outer.addView(readout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 8)
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }

        var isRegisterMode = false
        val tabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(14))
        }
        lateinit var loginTabBtn: TextView
        lateinit var regTabBtn: TextView
        lateinit var emailLbl: TextView
        lateinit var emailEt: EditText
        lateinit var confirmLbl: TextView
        lateinit var confirmEt: EditText
        lateinit var userLbl: TextView
        lateinit var submitBtn: TextView
        lateinit var errTv: TextView

        fun syncAuthMode(reg: Boolean) {
            isRegisterMode = reg
            loginTabBtn.setTextColor(if (!reg) C_TEXT else C_MUTED)
            loginTabBtn.background = boxDrawable(if (!reg) C_SURFACE2 else C_SURFACE, if (!reg) C_BORDER_STRONG else C_BORDER, 6)
            regTabBtn.setTextColor(if (reg) C_TEXT else C_MUTED)
            regTabBtn.background = boxDrawable(if (reg) C_SURFACE2 else C_SURFACE, if (reg) C_BORDER_STRONG else C_BORDER, 6)

            userLbl.text = if (reg) "Username" else "Username atau email"
            emailLbl.visibility = if (reg) View.VISIBLE else View.GONE
            emailEt.visibility = if (reg) View.VISIBLE else View.GONE
            confirmLbl.visibility = if (reg) View.VISIBLE else View.GONE
            confirmEt.visibility = if (reg) View.VISIBLE else View.GONE
            submitBtn.text = if (reg) "Daftar & Masuk" else "Login"
            errTv.visibility = View.GONE
            animateFadeSlideIn(card, 6f, 180L)
        }

        fun makeGateTab(label: String, active: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            setTextColor(if (active) C_TEXT else C_MUTED)
            textSize = 12.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            background = boxDrawable(if (active) C_SURFACE2 else C_SURFACE, if (active) C_BORDER_STRONG else C_BORDER, 6)
            setPadding(dp(10), dp(9), dp(10), dp(9))
            attachSpringPress(this)
            setOnClickListener { onClick() }
        }
        loginTabBtn = makeGateTab("Login", true) { syncAuthMode(false) }
        regTabBtn = makeGateTab("Daftar Akun", false) { syncAuthMode(true) }
        tabRow.addView(loginTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tabRow.addView(regTabBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(tabRow)

        val defaultUrl = store.loadAuthServerUrl().ifBlank { DEFAULT_AUTH_URL }
        val urlToggle = makeLabel("Auth endpoint: $defaultUrl (ubah)", C_MUTED, 10.5f).apply {
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, dp(2), 0, dp(6))
        }
        val urlEt = EditText(this).apply {
            visibility = View.GONE
            setText(defaultUrl)
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 11.5f
            hint = DEFAULT_AUTH_URL
            setHintTextColor(C_MUTED)
            background = boxDrawable(C_BG, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        gateUrlEt = urlEt
        urlToggle.setOnClickListener {
            urlEt.visibility = if (urlEt.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (urlEt.visibility == View.VISIBLE) probeGateAuth()
        }
        card.addView(urlToggle)
        card.addView(urlEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        userLbl = makeLabel("Username atau Email", C_MUTED, 11.5f)
        card.addView(userLbl)
        val userEt = EditText(this).apply {
            setTextColor(C_TEXT)
            textSize = 13.5f
            hint = "username"
            setHintTextColor(C_MUTED)
            background = boxDrawable(C_BG, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        card.addView(userEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        emailLbl = makeLabel("Email", C_MUTED, 11.5f).apply { visibility = View.GONE }
        card.addView(emailLbl)
        emailEt = EditText(this).apply {
            visibility = View.GONE
            setTextColor(C_TEXT)
            textSize = 13.5f
            hint = "nama@domain.com"
            setHintTextColor(C_MUTED)
            background = boxDrawable(C_BG, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        card.addView(emailEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        card.addView(makeLabel("Password", C_MUTED, 11.5f))
        val pwEt = EditText(this).apply {
            setTextColor(C_TEXT)
            textSize = 13.5f
            hint = "Minimal 6 karakter"
            setHintTextColor(C_MUTED)
            background = boxDrawable(C_BG, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        card.addView(pwEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        confirmLbl = makeLabel("Konfirmasi Password", C_MUTED, 11.5f).apply { visibility = View.GONE }
        card.addView(confirmLbl)
        confirmEt = EditText(this).apply {
            visibility = View.GONE
            setTextColor(C_TEXT)
            textSize = 13.5f
            hint = "Ulangi password"
            setHintTextColor(C_MUTED)
            background = boxDrawable(C_BG, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        card.addView(confirmEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        errTv = TextView(this).apply {
            visibility = View.GONE
            setTextColor(C_TEXT)
            textSize = 12f
            background = boxDrawable(0x28DC3C3D, 0x66DC3C3D, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        card.addView(errTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        submitBtn = makeSmallBtn("Login", C_BLUE, C_TEXT) {
            val srvUrl = urlEt.text.toString().trim()
            val uVal = userEt.text.toString().trim()
            val pVal = pwEt.text.toString()
            if (srvUrl.isEmpty() || uVal.isEmpty() || pVal.isEmpty()) {
                errTv.visibility = View.VISIBLE
                errTv.text = "Isi Auth Server URL, username, dan password."
                return@makeSmallBtn
            }
            if (isRegisterMode) {
                val eVal = emailEt.text.toString().trim()
                val cVal = confirmEt.text.toString()
                if (eVal.isEmpty()) {
                    errTv.visibility = View.VISIBLE
                    errTv.text = "Email wajib diisi untuk pendaftaran."
                    return@makeSmallBtn
                }
                if (pVal != cVal) {
                    errTv.visibility = View.VISIBLE
                    errTv.text = "Konfirmasi password tidak cocok."
                    return@makeSmallBtn
                }
            }

            errTv.visibility = View.GONE
            submitBtn.isEnabled = false
            submitBtn.text = if (isRegisterMode) "Mendaftarkan…" else "Memeriksa…"

            bgPool.execute {
                val res = if (isRegisterMode) {
                    AuthClient.register(srvUrl, uVal, emailEt.text.toString().trim(), pVal)
                } else {
                    AuthClient.login(srvUrl, uVal, pVal)
                }
                ui.post {
                    submitBtn.isEnabled = true
                    submitBtn.text = if (isRegisterMode) "Daftar & Masuk" else "Login"
                    res.onSuccess { sess ->
                        store.saveAuthServerUrl(srvUrl)
                        store.saveUserSession(sess)
                        currentUser = sess
                        pwEt.setText("")
                        confirmEt.setText("")
                        enterWorkspace(promptHostIfEmpty = true)
                    }.onFailure { err ->
                        errTv.visibility = View.VISIBLE
                        errTv.text = err.message ?: "Autentikasi gagal"
                    }
                }
            }
        }.apply {
            gravity = Gravity.CENTER
            textSize = 13.5f
            background = boxDrawable(C_BLUE, C_BORDER_STRONG, 6)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        card.addView(submitBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        card.addView(makeLabel("Akun tersimpan di SQLite pada VPS Anda. Password di-hash dengan PBKDF2 — server tidak pernah menerima password dalam teks terbuka.", C_MUTED, 10.5f).apply {
            gravity = Gravity.CENTER
            setLineSpacing(dp(1).toFloat(), 1.08f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        })

        outer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(18)
        })
        scroll.addView(outer)
        return scroll
    }

    private fun switchTab(idx: Int) {
        val changed = activeTab != idx
        activeTab = idx
        tabViews.forEachIndexed { i, tv ->
            val active = i == idx
            tv.background = boxDrawable(if (active) C_SURFACE2 else C_SURFACE, if (active) C_BORDER_STRONG else C_BORDER, 6)
            tv.setTextColor(if (active) C_TEXT else C_MUTED)
            tv.setTypeface(if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
        }
        val targetView: View = when (idx) {
            0 -> telemetryPage
            1 -> sshPage
            2 -> tasksPage
            else -> agenticPage
        }
        telemetryPage.visibility = if (idx == 0) View.VISIBLE else View.GONE
        sshPage.visibility = if (idx == 1) View.VISIBLE else View.GONE
        tasksPage.visibility = if (idx == 2) View.VISIBLE else View.GONE
        agenticPage.visibility = if (idx == 3) View.VISIBLE else View.GONE
        if (changed) {
            animateFadeSlideIn(targetView, 10f, 210L)
        }
        if (idx == 0) renderCharts()
        if (idx == 3 && activeHostId != null && agentScannedHostId != activeHostId) {
            scanVpsAgents()
        }
    }

    private fun animateFadeSlideIn(v: View, offsetDp: Float = 10f, dur: Long = 220L) {
        v.animate().cancel()
        v.alpha = 0f
        v.translationY = offsetDp * resources.displayMetrics.density
        v.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(dur)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachSpringPress(v: View) {
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(80L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(180L).setInterpolator(OvershootInterpolator(1.6f)).start()
                }
            }
            false
        }
    }

    private fun buildTelemetryPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(16))
        }

        // Single Filter Row
        val filterScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        filterRow.addView(makeLabel("Window ", C_MUTED, 11f))
        windowPills = listOf(60 to "1m", 300 to "5m", 0 to "All").map { (sec, lbl) ->
            val tv = makePill(lbl, sec == windowSec) {
                windowSec = sec
                updateFilterPills()
                renderCharts()
            }
            filterRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
            sec to tv
        }
        filterRow.addView(makeLabel("   Poll ", C_MUTED, 11f))
        pollPills = listOf(2000L to "2s", 5000L to "5s", 10000L to "10s", 0L to "Paused").map { (ms, lbl) ->
            val tv = makePill(lbl, ms == pollMs) {
                pollMs = ms
                updateFilterPills()
                restartPollTimer()
            }
            filterRow.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            })
            ms to tv
        }
        filterScroll.addView(filterRow)
        col.addView(filterScroll)

        errBanner = TextView(this).apply {
            visibility = View.GONE
            setTextColor(C_TEXT)
            textSize = 12f
            background = boxDrawable(0x28DC3C3D, 0x66DC3C3D, 6)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        col.addView(errBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })

        // 2x2 KPI Grid
        val kpiRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val cpuCard = makeKpiCard("CPU utilization")
        kpiCpuVal = cpuCard.second; kpiCpuSub = cpuCard.third; kpiCpuBadge = cpuCard.fourth
        val memCard = makeKpiCard("Memory used")
        kpiMemVal = memCard.second; kpiMemSub = memCard.third; kpiMemBadge = memCard.fourth
        kpiRow1.addView(cpuCard.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        kpiRow1.addView(memCard.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(kpiRow1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val kpiRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val loadCard = makeKpiCard("Load average")
        kpiLoadVal = loadCard.second; kpiLoadSub = loadCard.third; kpiLoadBadge = loadCard.fourth
        val netCard = makeKpiCard("Network")
        kpiNetVal = netCard.second; kpiNetSub = netCard.third; kpiNetBadge = netCard.fourth
        kpiRow2.addView(loadCard.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        kpiRow2.addView(netCard.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(kpiRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        // 3 Charts
        chartCpu = TelemetryChartView(this)
        col.addView(wrapChartCard("CPU breakdown (%)", listOf("Total" to C_BLUE, "User" to C_AQUA, "IOWait" to C_ORANGE), chartCpu))
        chartMem = TelemetryChartView(this)
        col.addView(wrapChartCard("Memory utilization (%)", emptyList(), chartMem))
        chartNet = TelemetryChartView(this)
        col.addView(wrapChartCard("Network traffic (KB/s)", listOf("RX" to C_BLUE, "TX" to C_ORANGE), chartNet))

        // Disks, Top Processes, Listening Sockets
        diskBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(wrapPanelCard("Filesystems", diskBox))

        procBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(wrapPanelCard("Top processes (CPU)", procBox))

        portBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(wrapPanelCard("Listening sockets", portBox))

        scroll.addView(col)
        return scroll
    }

    private fun buildSshPage(): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
        }

        // SSH Toolbar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        sshBadge = TextView(this).apply {
            text = "Disconnected"
            setTextColor(C_MUTED)
            textSize = 11.5f
        }
        val btnConn = makeSmallBtn("Connect", C_BLUE, C_TEXT) { connectShell() }
        val btnDisc = makeSmallBtn("Close", C_SURFACE2, C_TEXT) { disconnectShell() }
        val btnClr = makeSmallBtn("Clear", C_SURFACE2, C_TEXT) {
            ansi.clear()
            sshOutputTv.text = ""
        }
        bar.addView(sshBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(btnConn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        bar.addView(btnDisc, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        bar.addView(btnClr)
        page.addView(bar)

        // Terminal Scroll Output
        sshScroll = ScrollView(this).apply {
            setBackgroundColor(C_BG)
            isFillViewport = true
        }
        sshOutputTv = TextView(this).apply {
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 12f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setTextIsSelectable(true)
            text = "Tap Connect to start an interactive SSH PTY session.\n"
        }
        sshScroll.addView(sshOutputTv)
        page.addView(sshScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Direct Input Bar (Android soft keyboard)
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C_SURFACE)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        sshInputEt = EditText(this).apply {
            hint = "Type command or input…"
            setHintTextColor(C_MUTED)
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 13f
            background = boxDrawable(C_BG, C_BORDER_STRONG, 5)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, actionId, ev ->
                if (actionId == EditorInfo.IME_ACTION_SEND || (ev != null && ev.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)) {
                    sendSshInputLine()
                    true
                } else false
            }
        }
        val sendBtn = makeSmallBtn("Send ↵", C_BLUE, C_TEXT) { sendSshInputLine() }
        inputRow.addView(sshInputEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        inputRow.addView(sendBtn)
        page.addView(inputRow)

        // Touch SSH Accessory Keybar (Esc, Tab, Ctrl, Alt, Arrows, Symbols, ^C)
        val keyScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(C_SURFACE2)
        }
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        fun addKey(lbl: String, onTap: () -> Unit): TextView {
            val b = TextView(this).apply {
                text = lbl
                setTextColor(C_TEXT)
                setTypeface(Typeface.MONOSPACE)
                textSize = 12f
                gravity = Gravity.CENTER
                minWidth = dp(40)
                background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 5)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener { onTap() }
            }
            keyRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(5)
            })
            return b
        }

        addKey("Esc") { activeShell?.send("\u001b") }
        addKey("Tab") { activeShell?.send("\t") }
        ctrlBtn = addKey("Ctrl") {
            stickyCtrl = !stickyCtrl
            ctrlBtn.background = boxDrawable(if (stickyCtrl) C_BLUE else C_SURFACE, if (stickyCtrl) C_BLUE else C_BORDER_STRONG, 5)
        }
        altBtn = addKey("Alt") {
            stickyAlt = !stickyAlt
            altBtn.background = boxDrawable(if (stickyAlt) C_BLUE else C_SURFACE, if (stickyAlt) C_BLUE else C_BORDER_STRONG, 5)
        }
        addKey("↑") { activeShell?.send("\u001b[A") }
        addKey("↓") { activeShell?.send("\u001b[B") }
        addKey("←") { activeShell?.send("\u001b[D") }
        addKey("→") { activeShell?.send("\u001b[C") }
        addKey("|") { activeShell?.send("|") }
        addKey("/") { activeShell?.send("/") }
        addKey("-") { activeShell?.send("-") }
        addKey("~") { activeShell?.send("~") }
        addKey("^C") { activeShell?.send("\u0003") }

        keyScroll.addView(keyRow)
        page.addView(keyScroll)
        return page
    }

    private fun sendSshInputLine() {
        val sh = activeShell
        if (sh == null) {
            Toast.makeText(this, "Connect SSH first", Toast.LENGTH_SHORT).show()
            return
        }
        val raw = sshInputEt.text.toString()
        sshInputEt.setText("")
        if (raw.isEmpty()) {
            sh.send("\r")
            return
        }
        if ((stickyCtrl || stickyAlt) && raw.length == 1) {
            var ch = raw[0]
            if (stickyCtrl) {
                val up = ch.uppercaseChar().code
                if (up in 64..95) ch = (up - 64).toChar()
            }
            val payload = if (stickyAlt) "\u001b$ch" else "$ch"
            stickyCtrl = false
            stickyAlt = false
            ctrlBtn.background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 5)
            altBtn.background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 5)
            sh.send(payload)
            return
        }
        sh.send("$raw\r")
    }

    private fun buildTasksPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(16))
        }

        val formRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        taskCmdEt = EditText(this).apply {
            hint = "Command (e.g. systemctl status nginx)"
            setHintTextColor(C_MUTED)
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 12.5f
            background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 5)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val runBtn = makeSmallBtn("Run", C_BLUE, C_TEXT) { runOneShotTask(taskCmdEt.text.toString()) }
        val saveBtn = makeSmallBtn("Save", C_SURFACE2, C_TEXT) {
            val cmd = taskCmdEt.text.toString().trim()
            if (cmd.isNotEmpty()) {
                val nameInput = EditText(this).apply { setText(cmd.take(26)) }
                AlertDialog.Builder(this)
                    .setTitle("Save Task Preset")
                    .setView(nameInput)
                    .setPositiveButton("Save") { _, _ ->
                        val title = nameInput.text.toString().trim().ifEmpty { cmd.take(26) }
                        tasks.add(TaskPreset(UUID.randomUUID().toString().take(8), title, cmd))
                        store.saveTasks(tasks)
                        renderTaskPresets()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        formRow.addView(taskCmdEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        formRow.addView(runBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) })
        formRow.addView(saveBtn)
        col.addView(formRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        col.addView(makeLabel("Presets", C_MUTED, 11.5f))
        val presetScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        taskPresetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(10))
        }
        presetScroll.addView(taskPresetsRow)
        col.addView(presetScroll)

        val outHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        outHead.addView(makeLabel("Output", C_MUTED, 11.5f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        taskExitTv = TextView(this).apply {
            text = ""
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
        }
        outHead.addView(taskExitTv)
        col.addView(outHead)

        taskOutTv = TextView(this).apply {
            text = "Tap a preset or enter a command above."
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 11.5f
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minHeight = dp(160)
            setTextIsSelectable(true)
        }
        col.addView(taskOutTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        col.addView(makeLabel("Recent executions", C_MUTED, 11.5f))
        taskHistBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        col.addView(taskHistBox)

        scroll.addView(col)
        return scroll
    }

    private fun buildAgenticPage(): ScrollView {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(16))
        }

        // Sub-navigation: Agent Chat (Codex/Antigravity) | Daily Automations
        val subRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        agSubChatBtn = makePill("Agent Workspace", true) { switchAgenticSubTab(0) }
        agSubAutoBtn = makePill("Daily Automations", false) { switchAgenticSubTab(1) }
        subRow.addView(agSubChatBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER
            marginEnd = dp(6)
        })
        subRow.addView(agSubAutoBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER
        })
        agSubChatBtn.gravity = Gravity.CENTER
        agSubAutoBtn.gravity = Gravity.CENTER
        col.addView(subRow)

        // Connection Card (Auto-detects VPS AI or shows API Key fallback)
        val connCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
            setPadding(dp(11), dp(10), dp(11), dp(10))
        }
        val topHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topHead.addView(makeLabel("AI Engine", C_TEXT, 13.5f).apply { setTypeface(Typeface.DEFAULT_BOLD) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        agConnPill = TextView(this).apply {
            text = "● Not scanned"
            setTextColor(C_MUTED)
            textSize = 11f
            background = boxDrawable(C_SURFACE2, C_BORDER, 99)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        topHead.addView(agConnPill)
        connCard.addView(topHead)

        agConnDesc = makeLabel("Auto-detects AI on VPS or falls back to API Key.", C_MUTED, 11.5f).apply {
            setPadding(0, dp(4), 0, dp(8))
        }
        connCard.addView(agConnDesc)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(makeSmallBtn("Scan VPS AI", C_SURFACE2, C_TEXT) {
            agentUseApiKeyOverride = false
            scanVpsAgents()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        btnRow.addView(makeSmallBtn("API Key Menu", C_SURFACE2, C_TEXT) {
            agentUseApiKeyOverride = !agentUseApiKeyOverride || detectedAgents.isEmpty()
            renderAgentConnectionState()
        })
        connCard.addView(btnRow)

        agVpsBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        agVpsBar.addView(makeLabel("Connected VPS Agent", C_MUTED, 11f))
        agVpsSpinner = Spinner(this)
        agVpsSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                selectedVpsAgentIdx = pos
                renderAgentConnectionState()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        agVpsBar.addView(agVpsSpinner)
        connCard.addView(agVpsBar)

        agApiKeyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        agFallbackNotice = TextView(this).apply {
            text = "No AI detected on VPS. Configure API key below:"
            setTextColor(C_TEXT)
            textSize = 11.5f
            background = boxDrawable(0x1FFBB315, 0x55FBB315, 5)
            setPadding(dp(9), dp(7), dp(9), dp(7))
        }
        agApiKeyCard.addView(agFallbackNotice, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        val providers = listOf("anthropic", "openai", "gemini", "openai_compatible")
        agProvSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, providers)
            setSelection(providers.indexOf(agentApiCfg.provider).coerceAtLeast(0))
        }
        agApiKeyCard.addView(makeLabel("Provider", C_MUTED, 11f))
        agApiKeyCard.addView(agProvSpinner)

        agModelEt = EditText(this).apply {
            setText(agentApiCfg.model)
            setTextColor(C_TEXT)
            textSize = 12.5f
            hint = "claude-opus-5-5"
            setHintTextColor(C_MUTED)
        }
        agApiKeyCard.addView(makeLabel("Model ID", C_MUTED, 11f))
        agApiKeyCard.addView(agModelEt)

        agKeyEt = EditText(this).apply {
            setText(agentApiCfg.apiKey)
            setTextColor(C_TEXT)
            textSize = 12.5f
            hint = "sk-ant-... / sk-... / AIza..."
            setHintTextColor(C_MUTED)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        agApiKeyCard.addView(makeLabel("API Key", C_MUTED, 11f))
        agApiKeyCard.addView(agKeyEt)

        agBaseUrlEt = EditText(this).apply {
            setText(agentApiCfg.baseUrl)
            setTextColor(C_TEXT)
            textSize = 12.5f
            hint = "https://api.openai.com/v1"
            setHintTextColor(C_MUTED)
        }
        val baseUrlLbl = makeLabel("Custom Base URL (OpenAI-Compatible)", C_MUTED, 11f)
        agApiKeyCard.addView(baseUrlLbl)
        agApiKeyCard.addView(agBaseUrlEt)

        agProvSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val p = providers[pos]
                val isCompat = p == "openai_compatible"
                baseUrlLbl.visibility = if (isCompat) View.VISIBLE else View.GONE
                agBaseUrlEt.visibility = if (isCompat) View.VISIBLE else View.GONE
                if (agModelEt.text.toString().isBlank() || agModelEt.text.toString() in listOf("claude-opus-5-5", "gpt-4o", "gemini-2.5-pro")) {
                    agModelEt.setText(AgentEngine.defaultModelFor(p))
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        val keyFoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        agKeyStatusTv = makeLabel(if (agentApiCfg.apiKey.isNotBlank()) "Key saved" else "No key saved", C_MUTED, 11f)
        agRemoveKeyBtn = makeSmallBtn("Remove Key", C_SURFACE2, C_CRIT) {
            agentApiCfg = AgentApiConfig(provider = agentApiCfg.provider, model = agentApiCfg.model, apiKey = "", baseUrl = "")
            store.saveAgentConfig(agentApiCfg)
            agKeyEt.setText("")
            agentUseApiKeyOverride = false
            Toast.makeText(this, "API key removed", Toast.LENGTH_SHORT).show()
            scanVpsAgents()
        }.apply {
            visibility = if (agentApiCfg.apiKey.isNotBlank()) View.VISIBLE else View.GONE
        }
        val saveKeyBtn = makeSmallBtn("Save & Connect", C_BLUE, C_TEXT) {
            val prov = providers[agProvSpinner.selectedItemPosition]
            val mod = agModelEt.text.toString().trim().ifEmpty { AgentEngine.defaultModelFor(prov) }
            val key = agKeyEt.text.toString().trim()
            if (key.isEmpty()) {
                Toast.makeText(this, "Enter an API key", Toast.LENGTH_SHORT).show()
                return@makeSmallBtn
            }
            agentApiCfg = AgentApiConfig(prov, mod, key, agBaseUrlEt.text.toString().trim())
            store.saveAgentConfig(agentApiCfg)
            renderAgentConnectionState()
            Toast.makeText(this, "API key saved", Toast.LENGTH_SHORT).show()
        }
        keyFoot.addView(agKeyStatusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        keyFoot.addView(agRemoveKeyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        keyFoot.addView(saveKeyBtn)
        agApiKeyCard.addView(keyFoot)
        connCard.addView(agApiKeyCard)
        col.addView(connCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        // === Panel 1: Antigravity / Codex Standalone Agent Workspace ===
        agWorkspacePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Workspace CWD + Controls Bar
        val cwdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        cwdRow.addView(makeLabel("cwd ", C_MUTED, 11.5f).apply { setTypeface(Typeface.MONOSPACE) })
        agCwdEt = EditText(this).apply {
            setText("~")
            setTextColor(C_TEXT)
            setTypeface(Typeface.MONOSPACE)
            textSize = 12f
            background = boxDrawable(C_SURFACE, C_BORDER, 5)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            isSingleLine = true
        }
        val newChatBtn = makeSmallBtn("New Chat", C_SURFACE2, C_TEXT) {
            val h = activeHost() ?: return@makeSmallBtn
            chatItems.clear()
            store.saveChat(h.id, chatItems)
            pendingApproval = null
            agApprovalCard.visibility = View.GONE
            renderChatThread()
        }
        cwdRow.addView(agCwdEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        cwdRow.addView(newChatBtn)
        agWorkspacePanel.addView(cwdRow)

        agAutoExecCb = CheckBox(this).apply {
            text = "Autonomous mode (run tools/commands without asking)"
            setTextColor(C_MUTED)
            textSize = 12f
            isChecked = true
        }
        agWorkspacePanel.addView(agAutoExecCb)

        // Chat Thread Container
        agChatScroll = ScrollView(this).apply {
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
        }
        agChatThread = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutTransition = LayoutTransition().apply {
                setDuration(180L)
            }
        }
        agChatScroll.addView(agChatThread)
        agWorkspacePanel.addView(agChatScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(330)).apply {
            topMargin = dp(4)
            bottomMargin = dp(8)
        })

        // Approval Gate Box (when Autonomous mode is unchecked)
        agApprovalCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = boxDrawable(0x1E338CED, 0x88338CED.toInt(), 6)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        agApprovalCard.addView(makeLabel("Confirm action on VPS:", C_TEXT, 12f).apply { setTypeface(Typeface.DEFAULT_BOLD) })
        agApprovalCmdTv = makeLabel("", C_TEXT, 12f).apply {
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, dp(4), 0, dp(4))
        }
        agApprovalReasonTv = makeLabel("", C_MUTED, 11f)
        val apBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        apBtns.addView(makeSmallBtn("Approve & Run", C_BLUE, C_TEXT) { resumePendingApproval(true) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        apBtns.addView(makeSmallBtn("Skip", C_SURFACE2, C_TEXT) { resumePendingApproval(false) })
        agApprovalCard.addView(agApprovalCmdTv)
        agApprovalCard.addView(agApprovalReasonTv)
        agApprovalCard.addView(apBtns)
        agWorkspacePanel.addView(agApprovalCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

        // Quick Prompt Chips
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        val quickPrompts = listOf(
            "Full Server Health" to "Inspect CPU, RAM, disk, failed systemd services, and top processes. Give a concise health report.",
            "Deploy / Check Nginx" to "Check nginx status, config test, and active site configs in /etc/nginx.",
            "Docker Audit" to "List all Docker containers, resource stats, and check logs of any unhealthy container.",
            "Security & Ports" to "Audit open listening ports, UFW/iptables status, and recent failed SSH login attempts.",
        )
        for ((lbl, pr) in quickPrompts) {
            val c = makePill(lbl, false) {
                agPromptEt.setText(pr)
                runAgentAutomation(pr)
            }
            chipRow.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(5) })
        }
        chipScroll.addView(chipRow)
        agWorkspacePanel.addView(chipScroll)

        // Prompt Composer
        val promptRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        agPromptEt = EditText(this).apply {
            hint = "Ask agent to build, fix, deploy, or inspect anything on VPS…"
            setHintTextColor(C_MUTED)
            setTextColor(C_TEXT)
            textSize = 13f
            maxLines = 4
            background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 6)
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        agSendBtn = makeSmallBtn("Run ↵", C_BLUE, C_TEXT) {
            val p = agPromptEt.text.toString().trim()
            if (p.isNotEmpty() && !agentRunning) {
                agPromptEt.setText("")
                runAgentAutomation(p)
            }
        }
        agStopBtn = makeSmallBtn("Stop", C_CRIT, C_TEXT) {
            agentCancelFlag.set(true)
        }.apply { visibility = View.GONE }
        promptRow.addView(agPromptEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        promptRow.addView(agSendBtn)
        promptRow.addView(agStopBtn)
        agWorkspacePanel.addView(promptRow)

        col.addView(agWorkspacePanel)

        // === Panel 2: Daily Scheduled Automations ===
        agAutomationsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val autoHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        autoHead.addView(makeLabel("Daily Scheduled Tasks", C_TEXT, 14f).apply { setTypeface(Typeface.DEFAULT_BOLD) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        autoHead.addView(makeSmallBtn("+ New Automation", C_BLUE, C_TEXT) { showAutomationDialog(null) })
        agAutomationsPanel.addView(autoHead)

        agAutomationsPanel.addView(makeLabel("Tasks run automatically every day at the scheduled time until the end date.", C_MUTED, 11.5f).apply {
            setPadding(0, 0, 0, dp(10))
        })

        agAutoListBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = LayoutTransition().apply { setDuration(180L) }
        }
        agAutomationsPanel.addView(agAutoListBox)

        agAutomationsPanel.addView(makeLabel("Automation Execution History", C_MUTED, 12f).apply {
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, dp(10), 0, dp(6))
        })
        agAutoLogsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        agAutomationsPanel.addView(agAutoLogsBox)

        col.addView(agAutomationsPanel)

        scroll.addView(col)
        return scroll
    }

    private fun switchAgenticSubTab(idx: Int) {
        val changed = agSubTab != idx
        agSubTab = idx
        val cAct = idx == 0
        agSubChatBtn.setTextColor(if (cAct) C_TEXT else C_MUTED)
        agSubChatBtn.background = boxDrawable(if (cAct) C_SURFACE2 else C_SURFACE, if (cAct) C_BORDER_STRONG else C_BORDER, 6)
        agSubAutoBtn.setTextColor(if (!cAct) C_TEXT else C_MUTED)
        agSubAutoBtn.background = boxDrawable(if (!cAct) C_SURFACE2 else C_SURFACE, if (!cAct) C_BORDER_STRONG else C_BORDER, 6)
        agWorkspacePanel.visibility = if (cAct) View.VISIBLE else View.GONE
        agAutomationsPanel.visibility = if (!cAct) View.VISIBLE else View.GONE
        if (changed) {
            animateFadeSlideIn(if (cAct) agWorkspacePanel else agAutomationsPanel, 8f, 180L)
        }
        if (!cAct) renderAutomationsList()
    }

    private fun scanVpsAgents() {
        val h = activeHost() ?: return
        agConnPill.text = "● Scanning VPS…"
        agConnPill.setTextColor(C_WARN)
        Thread {
            val res = agentEngine.detectAgents(h)
            ui.post {
                if (activeHost()?.id != h.id) return@post
                agentScannedHostId = h.id
                res.onSuccess { list ->
                    detectedAgents = list
                    selectedVpsAgentIdx = 0
                    val labels = list.map { it.label }
                    agVpsSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                    renderAgentConnectionState()
                }.onFailure { err ->
                    detectedAgents = emptyList()
                    agFallbackNotice.text = "Scan failed (${err.message}). Configure API key or retry."
                    renderAgentConnectionState()
                }
            }
        }.start()
    }

    private fun renderAgentConnectionState() {
        val hasVps = detectedAgents.isNotEmpty()
        val usingApiKey = agentUseApiKeyOverride || !hasVps
        agVpsBar.visibility = if (hasVps) View.VISIBLE else View.GONE

        if (hasVps && !usingApiKey) {
            val ag = detectedAgents.getOrElse(selectedVpsAgentIdx) { detectedAgents.first() }
            agConnPill.text = "● Connected: ${ag.label}"
            agConnPill.setTextColor(C_GOOD)
            agConnDesc.text = "Auto-connected to ${ag.label} on VPS."
            agApiKeyCard.visibility = View.GONE
        } else {
            agApiKeyCard.visibility = View.VISIBLE
            val hasKey = agentApiCfg.apiKey.isNotBlank()
            agRemoveKeyBtn.visibility = if (hasKey) View.VISIBLE else View.GONE
            agKeyStatusTv.text = if (hasKey) "Key saved (${agentApiCfg.provider})" else "No key saved"
            agFallbackNotice.text = if (hasVps) {
                "Manual API Key override active (VPS agent bypassed)."
            } else {
                "No AI or agent CLI detected on this VPS. Enter an API key below to automate."
            }
            if (agentApiCfg.apiKey.isNotBlank()) {
                agConnPill.text = "● API Key (${agentApiCfg.provider})"
                agConnPill.setTextColor(C_GOOD)
                agConnDesc.text = "Using ${agentApiCfg.provider} (${agentApiCfg.model}) via API key."
            } else {
                agConnPill.text = "■ API Key Required"
                agConnPill.setTextColor(C_CRIT)
                agConnDesc.text = "No AI found on VPS — save an API key below."
            }
        }
    }

    private fun hostContextString(h: VpsHost): String {
        val s = lastSnapshot
        if (s == null || !s.online) return "${h.name} (${h.user}@${h.host}:${h.port})"
        return "${s.hostname} | ${s.osName} | ${s.cores} cores | CPU ${s.cpuTotal}% | Mem ${s.memPct}% | Load ${s.load1}"
    }

    private fun loadHostChat() {
        val h = activeHost()
        if (h == null) {
            chatItems.clear()
            agCwdEt.setText("~")
        } else {
            chatItems = store.loadChat(h.id)
            agCwdEt.setText(store.loadCwd(h.id))
        }
        renderChatThread()
    }

    private fun renderChatThread() {
        liveStreamTv = null
        agChatThread.removeAllViews()
        if (chatItems.isEmpty() && !agentRunning) {
            agChatThread.addView(makeLabel("Standalone VPS Agent ready. Ask it to edit configs, write code, deploy services, or troubleshoot anything on the active server.", C_MUTED, 12f))
            return
        }
        for (item in chatItems) {
            val isUser = item.role == "user"
            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = boxDrawable(if (isUser) 0x22338CED else C_SURFACE2, if (isUser) 0x55338CED else C_BORDER, 6)
                setPadding(dp(9), dp(8), dp(9), dp(8))
            }
            bubble.addView(makeLabel(if (isUser) "You" else "Agent", if (isUser) C_BLUE else C_GOOD, 10.5f).apply {
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(0, 0, 0, dp(3))
            })
            for (st in item.steps) {
                bubble.addView(renderStepView(st))
            }
            if (item.text.isNotBlank()) {
                bubble.addView(TextView(this).apply {
                    text = item.text
                    setTextColor(C_TEXT)
                    textSize = 12.5f
                    setTextIsSelectable(true)
                })
            }
            agChatThread.addView(bubble, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
        if (agentRunning) {
            val liveCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = boxDrawable(C_SURFACE2, C_BORDER_STRONG, 6)
                setPadding(dp(9), dp(8), dp(9), dp(8))
            }
            liveCard.addView(makeLabel("Agent working on VPS…", C_WARN, 11.5f).apply {
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(0, 0, 0, dp(4))
            })
            for (st in liveSteps) {
                liveCard.addView(renderStepView(st))
            }
            val streamTv = makeLabel(liveStreamText.takeLast(1800), C_MUTED, 11f).apply {
                setTypeface(Typeface.MONOSPACE)
                setPadding(0, dp(4), 0, 0)
                visibility = if (liveStreamText.isNotBlank()) View.VISIBLE else View.GONE
            }
            liveStreamTv = streamTv
            liveCard.addView(streamTv)
            agChatThread.addView(liveCard)
        }
        agChatScroll.post { agChatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderStepView(st: AgentStep): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = boxDrawable(C_BG, C_BORDER, 4)
        setPadding(dp(7), dp(6), dp(7), dp(6))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(5)
        }
        addView(makeLabel("Step ${st.step} · exit ${st.exitCode} · ${st.durationMs}ms · ${st.reason}", if (st.exitCode == 0) C_GOOD else C_WARN, 10.5f))
        addView(makeLabel("$ ${st.cmd}", C_TEXT, 11f).apply {
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, dp(2), 0, dp(2))
        })
        if (st.output.isNotBlank()) {
            addView(makeLabel(st.output.take(1200), C_MUTED, 10.5f).apply {
                setTypeface(Typeface.MONOSPACE)
                setTextIsSelectable(true)
            })
        }
    }

    private fun setAgentBusy(busy: Boolean) {
        agentRunning = busy
        agSendBtn.visibility = if (busy) View.GONE else View.VISIBLE
        agStopBtn.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun runAgentAutomation(prompt: String) {
        val h = activeHost() ?: return
        val cwd = agCwdEt.text.toString().trim().ifEmpty { "~" }
        store.saveCwd(h.id, cwd)

        val prior = chatItems.toList()
        chatItems.add(AgentChatItem(UUID.randomUUID().toString().take(8), "user", prompt))
        store.saveChat(h.id, chatItems)

        val hasVps = detectedAgents.isNotEmpty() && !agentUseApiKeyOverride
        val vpsAg = if (hasVps) detectedAgents.getOrElse(selectedVpsAgentIdx) { detectedAgents.first() } else null
        val autoExec = agAutoExecCb.isChecked
        val ctx = hostContextString(h)

        agApprovalCard.visibility = View.GONE
        pendingApproval = null
        liveSteps.clear()
        liveStreamText = ""
        agentCancelFlag.set(false)
        setAgentBusy(true)
        renderChatThread()

        Thread {
            val out = runCatching {
                agentEngine.startOrResumeLoop(
                    host = h,
                    vpsAgent = vpsAg,
                    apiConfig = agentApiCfg,
                    prompt = prompt,
                    hostCtx = ctx,
                    cwd = cwd,
                    priorChat = prior,
                    autoExecute = autoExec,
                    cancelFlag = agentCancelFlag,
                    onLiveOutput = { chunk ->
                        ui.post {
                            liveStreamText = chunk
                            val tv = liveStreamTv
                            if (tv != null) {
                                tv.visibility = View.VISIBLE
                                tv.text = chunk.takeLast(1800)
                                agChatScroll.post { agChatScroll.fullScroll(View.FOCUS_DOWN) }
                            } else {
                                renderChatThread()
                            }
                        }
                    },
                    onStep = { step ->
                        ui.post {
                            liveSteps.add(step)
                            renderChatThread()
                        }
                    },
                )
            }.getOrElse { err ->
                AgentRunOutcome("error", "Agent", liveSteps.toList(), "Error: ${err.message}")
            }
            ui.post { finishAgentTurn(h, out) }
        }.start()
    }

    private fun resumePendingApproval(approve: Boolean) {
        val h = activeHost() ?: return
        val pend = pendingApproval ?: return
        val hasVps = detectedAgents.isNotEmpty() && !agentUseApiKeyOverride
        val vpsAg = if (hasVps) detectedAgents.getOrElse(selectedVpsAgentIdx) { detectedAgents.first() } else null
        val autoExec = agAutoExecCb.isChecked

        agApprovalCard.visibility = View.GONE
        pendingApproval = null
        setAgentBusy(true)
        renderChatThread()

        Thread {
            val out = runCatching {
                agentEngine.startOrResumeLoop(
                    host = h,
                    vpsAgent = vpsAg,
                    apiConfig = agentApiCfg,
                    prompt = "",
                    hostCtx = "",
                    autoExecute = autoExec,
                    resumeSession = pend.state,
                    approvePending = approve,
                    cancelFlag = agentCancelFlag,
                    onStep = { step ->
                        ui.post {
                            liveSteps.add(step)
                            renderChatThread()
                        }
                    },
                )
            }.getOrElse { err ->
                AgentRunOutcome("error", "Agent", pend.state.steps, "Error: ${err.message}")
            }
            ui.post { finishAgentTurn(h, out) }
        }.start()
    }

    private fun finishAgentTurn(h: VpsHost, out: AgentRunOutcome) {
        setAgentBusy(false)
        val pend = out.pending
        pendingApproval = pend
        if (out.status == "awaiting_approval" && pend != null) {
            agApprovalCard.visibility = View.VISIBLE
            agApprovalCmdTv.text = "$ ${pend.cmd}"
            agApprovalReasonTv.text = pend.reason
            renderChatThread()
            return
        }
        agApprovalCard.visibility = View.GONE
        chatItems.add(
            AgentChatItem(
                id = UUID.randomUUID().toString().take(8),
                role = "assistant",
                text = out.summary,
                steps = out.steps,
            )
        )
        store.saveChat(h.id, chatItems)
        liveSteps.clear()
        liveStreamText = ""
        renderChatThread()
    }

    // --- Scheduled Daily Automations ---

    private fun renderAutomationsList() {
        val list = store.loadAutomations()
        agAutoListBox.removeAllViews()
        if (list.isEmpty()) {
            agAutoListBox.addView(makeLabel("No scheduled automations yet. Tap '+ New Automation' to create a daily task.", C_MUTED, 12f))
        } else {
            val dateFmt = SimpleDateFormat("MMM dd HH:mm", Locale.US)
            for (t in list) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = boxDrawable(C_SURFACE, C_BORDER, 6)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                val top = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(makeLabel(t.name, C_TEXT, 13.5f).apply { setTypeface(Typeface.DEFAULT_BOLD) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val stCol = if (t.enabled) C_GOOD else C_MUTED
                val stLbl = if (t.enabled) "● Active" else "■ Paused"
                top.addView(makeLabel(stLbl, stCol, 11f))
                card.addView(top)

                val rangeTxt = if (t.endDate.isBlank()) "${t.startDate.ifEmpty { "Today" }} → Forever" else "${t.startDate.ifEmpty { "Today" }} → ${t.endDate}"
                card.addView(makeLabel("${t.hostName} · ${if (t.mode == "shell") "Shell" else "AI Agent"} · Daily ${t.timeHm} ($rangeTxt)", C_BLUE, 11f).apply {
                    setPadding(0, dp(3), 0, dp(3))
                })
                card.addView(makeLabel(t.prompt, C_MUTED, 11.5f).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })

                val lastInfo = if (t.lastRunMs > 0L) "Last: ${dateFmt.format(Date(t.lastRunMs))} (${t.lastStatus})" else "Status: ${t.lastStatus}"
                card.addView(makeLabel(lastInfo, C_MUTED, 10.5f).apply { setPadding(0, dp(4), 0, dp(6)) })

                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                actions.addView(makeSmallBtn(if (t.enabled) "Pause" else "Enable", C_SURFACE2, C_TEXT) {
                    val items = store.loadAutomations()
                    val i = items.indexOfFirst { it.id == t.id }
                    if (i >= 0) {
                        val nextEnabled = !items[i].enabled
                        var updated = items[i].copy(enabled = nextEnabled, lastStatus = if (nextEnabled) "Scheduled" else "Paused")
                        if (nextEnabled) {
                            val nextMs = AutomationScheduler.scheduleNext(this, updated)
                            if (nextMs == null) {
                                Toast.makeText(this, "End date already passed — update End Date first.", Toast.LENGTH_SHORT).show()
                                return@makeSmallBtn
                            }
                        } else {
                            AutomationScheduler.cancel(this, updated.id)
                        }
                        items[i] = updated
                        store.saveAutomations(items)
                        renderAutomationsList()
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })

                actions.addView(makeSmallBtn("Run Now", C_BLUE, C_TEXT) {
                    val svcIntent = Intent(this, AutomationService::class.java).apply {
                        putExtra(AutomationScheduler.EXTRA_TASK_ID, t.id)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svcIntent) else startService(svcIntent)
                    Toast.makeText(this, "Running '${t.name}' in background…", Toast.LENGTH_SHORT).show()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })

                actions.addView(makeSmallBtn("Edit", C_SURFACE2, C_TEXT) { showAutomationDialog(t) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })

                actions.addView(makeSmallBtn("Delete", C_SURFACE2, C_CRIT) {
                    AutomationScheduler.cancel(this, t.id)
                    val items = store.loadAutomations().filterNot { it.id == t.id }
                    store.saveAutomations(items)
                    renderAutomationsList()
                })
                card.addView(actions)

                agAutoListBox.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
        }

        // Execution Logs
        val logs = store.loadAutomationLogs().take(15)
        agAutoLogsBox.removeAllViews()
        if (logs.isEmpty()) {
            agAutoLogsBox.addView(makeLabel("No execution logs yet.", C_MUTED, 11.5f))
        } else {
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            for (log in logs) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = boxDrawable(C_SURFACE, C_BORDER, 5)
                    setPadding(dp(9), dp(7), dp(9), dp(7))
                    setOnClickListener {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("${log.taskName} (${if (log.ok) "OK" else "Failed"})")
                            .setMessage(log.summary)
                            .setPositiveButton("Close", null)
                            .show()
                    }
                }
                row.addView(makeLabel("${fmt.format(Date(log.tsMs))} · ${log.taskName} (${log.hostName}) · ${if (log.ok) "OK" else "Failed"}", if (log.ok) C_GOOD else C_CRIT, 11f))
                row.addView(makeLabel(log.summary.take(140), C_MUTED, 11f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                agAutoLogsBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })
            }
        }
    }

    private fun showAutomationDialog(editing: AutomationTask?) {
        if (hosts.isEmpty()) {
            Toast.makeText(this, "Add a VPS host first", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4002)
        }

        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        var pickedTime = editing?.timeHm ?: "02:00"
        var pickedStart = editing?.startDate?.ifEmpty { todayStr } ?: todayStr
        var pickedEnd = editing?.endDate ?: ""

        val scroll = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }

        form.addView(makeLabel("Automation Name", C_MUTED, 11.5f))
        val nameEt = EditText(this).apply {
            setText(editing?.name ?: "")
            setTextColor(C_TEXT)
            hint = "e.g. Daily Health & Disk Cleanup"
            setHintTextColor(C_MUTED)
        }
        form.addView(nameEt)

        form.addView(makeLabel("Target VPS", C_MUTED, 11.5f))
        val hostSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, hosts.map { it.name })
            val curIdx = hosts.indexOfFirst { it.id == (editing?.hostId ?: activeHostId) }.coerceAtLeast(0)
            setSelection(curIdx)
        }
        form.addView(hostSpinner)

        form.addView(makeLabel("Task Mode", C_MUTED, 11.5f))
        val modeRg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbAgent = RadioButton(this).apply { text = "AI Agent Prompt"; id = View.generateViewId() }
        val rbShell = RadioButton(this).apply { text = "Shell Command"; id = View.generateViewId() }
        modeRg.addView(rbAgent)
        modeRg.addView(rbShell)
        modeRg.check(if (editing?.mode == "shell") rbShell.id else rbAgent.id)
        form.addView(modeRg)

        form.addView(makeLabel("Prompt / Command to Run Daily", C_MUTED, 11.5f))
        val promptEt = EditText(this).apply {
            setText(editing?.prompt ?: "")
            setTextColor(C_TEXT)
            minLines = 3
            hint = "e.g. Check disk usage, clean old tmp/logs if >80%, and verify docker & nginx are healthy."
            setHintTextColor(C_MUTED)
        }
        form.addView(promptEt)

        // Daily Time Picker
        form.addView(makeLabel("Daily Run Time", C_MUTED, 11.5f))
        val timeBtn = Button(this).apply { text = "Time: $pickedTime" }
        timeBtn.setOnClickListener {
            val parts = pickedTime.split(":")
            val h = parts.getOrNull(0)?.toIntOrNull() ?: 2
            val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
            TimePickerDialog(this, { _, hr, mn ->
                pickedTime = String.format(Locale.US, "%02d:%02d", hr, mn)
                timeBtn.text = "Time: $pickedTime"
            }, h, m, true).show()
        }
        form.addView(timeBtn)

        // Start Date Picker
        form.addView(makeLabel("Start Date", C_MUTED, 11.5f))
        val startBtn = Button(this).apply { text = "Start: $pickedStart" }
        startBtn.setOnClickListener {
            val cal = Calendar.getInstance()
            DatePickerDialog(this, { _, y, m, d ->
                pickedStart = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d)
                startBtn.text = "Start: $pickedStart"
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }
        form.addView(startBtn)

        // End Date ("Run Until") Picker + Indefinite checkbox
        form.addView(makeLabel("Run Until (End Date)", C_MUTED, 11.5f))
        val foreverCb = CheckBox(this).apply {
            text = "Run indefinitely (no end date)"
            setTextColor(C_TEXT)
            isChecked = pickedEnd.isBlank()
        }
        val endBtn = Button(this).apply {
            text = if (pickedEnd.isBlank()) "Pick End Date" else "Until: $pickedEnd"
            isEnabled = !foreverCb.isChecked
        }
        foreverCb.setOnCheckedChangeListener { _, checked ->
            endBtn.isEnabled = !checked
            if (checked) {
                pickedEnd = ""
                endBtn.text = "Pick End Date"
            } else if (pickedEnd.isBlank()) {
                val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 30) }
                pickedEnd = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(c.time)
                endBtn.text = "Until: $pickedEnd"
            }
        }
        endBtn.setOnClickListener {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 30) }
            DatePickerDialog(this, { _, y, m, d ->
                pickedEnd = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d)
                endBtn.text = "Until: $pickedEnd"
            }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
        }
        form.addView(foreverCb)
        form.addView(endBtn)

        scroll.addView(form)

        AlertDialog.Builder(this)
            .setTitle(if (editing == null) "New Daily Automation" else "Edit Automation")
            .setView(scroll)
            .setPositiveButton("Save & Schedule") { _, _ ->
                val targetHost = hosts[hostSpinner.selectedItemPosition]
                val pText = promptEt.text.toString().trim()
                if (pText.isEmpty()) {
                    Toast.makeText(this, "Prompt or command is required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val tName = nameEt.text.toString().trim().ifEmpty { pText.take(28) }
                val modeStr = if (modeRg.checkedRadioButtonId == rbShell.id) "shell" else "agent"
                val task = AutomationTask(
                    id = editing?.id ?: UUID.randomUUID().toString().take(10),
                    name = tName,
                    hostId = targetHost.id,
                    hostName = targetHost.name,
                    prompt = pText,
                    mode = modeStr,
                    timeHm = pickedTime,
                    startDate = pickedStart,
                    endDate = if (foreverCb.isChecked) "" else pickedEnd,
                    enabled = true,
                    lastRunMs = editing?.lastRunMs ?: 0L,
                    lastStatus = "Scheduled",
                    lastSummary = editing?.lastSummary ?: "",
                )
                val nextMs = AutomationScheduler.scheduleNext(this, task)
                if (nextMs == null) {
                    Toast.makeText(this, "End date is in the past — adjust End Date.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val list = store.loadAutomations()
                val idx = list.indexOfFirst { it.id == task.id }
                if (idx >= 0) list[idx] = task else list.add(0, task)
                store.saveAutomations(list)
                renderAutomationsList()
                val nextStr = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date(nextMs))
                Toast.makeText(this, "Scheduled! Next run: $nextStr", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun makeLabel(txt: String, col: Int, sizeSp: Float): TextView = TextView(this).apply {
        text = txt
        setTextColor(col)
        textSize = sizeSp
    }

    private fun makeSmallBtn(lbl: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = lbl
        setTextColor(fg)
        textSize = 12f
        setTypeface(Typeface.DEFAULT_BOLD)
        background = boxDrawable(bg, C_BORDER_STRONG, 5)
        setPadding(dp(11), dp(7), dp(11), dp(7))
        attachSpringPress(this)
        setOnClickListener { onClick() }
    }

    private fun makePill(lbl: String, active: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = lbl
        setTextColor(if (active) C_TEXT else C_MUTED)
        textSize = 11.5f
        background = boxDrawable(if (active) C_SURFACE2 else C_SURFACE, if (active) C_BORDER_STRONG else C_BORDER, 5)
        setPadding(dp(10), dp(5), dp(10), dp(5))
        attachSpringPress(this)
        setOnClickListener { onClick() }
    }

    private fun updateFilterPills() {
        for ((sec, tv) in windowPills) {
            val active = sec == windowSec
            tv.setTextColor(if (active) C_TEXT else C_MUTED)
            tv.background = boxDrawable(if (active) C_SURFACE2 else C_SURFACE, if (active) C_BORDER_STRONG else C_BORDER, 5)
        }
        for ((ms, tv) in pollPills) {
            val active = ms == pollMs
            tv.setTextColor(if (active) C_TEXT else C_MUTED)
            tv.background = boxDrawable(if (active) C_SURFACE2 else C_SURFACE, if (active) C_BORDER_STRONG else C_BORDER, 5)
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun makeKpiCard(title: String): Quad<LinearLayout, TextView, TextView, TextView> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
            setPadding(dp(11), dp(10), dp(11), dp(10))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lbl = TextView(this).apply {
            text = title
            setTextColor(C_MUTED)
            textSize = 11.5f
        }
        val badge = TextView(this).apply {
            text = ""
            setTextColor(C_MUTED)
            textSize = 11f
        }
        head.addView(lbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(badge)

        val value = TextView(this).apply {
            text = "—"
            setTextColor(C_TEXT)
            textSize = 22f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, dp(3), 0, dp(2))
        }
        val sub = TextView(this).apply {
            text = "—"
            setTextColor(C_MUTED)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(head)
        card.addView(value)
        card.addView(sub)
        return Quad(card, value, sub, badge)
    }

    private fun wrapChartCard(title: String, legendItems: List<Pair<String, Int>>, chart: TelemetryChartView): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
            setPadding(dp(11), dp(10), dp(11), dp(10))
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val t = TextView(this).apply {
            text = title
            setTextColor(C_TEXT)
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
        }
        head.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        for ((lbl, col) in legendItems) {
            val dot = View(this).apply { setBackgroundColor(col) }
            head.addView(dot, LinearLayout.LayoutParams(dp(10), dp(2)).apply { marginEnd = dp(4) })
            val lTv = TextView(this).apply {
                text = lbl
                setTextColor(C_MUTED)
                textSize = 10.5f
            }
            head.addView(lTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        card.addView(head)
        card.addView(chart)
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
        return card
    }

    private fun wrapPanelCard(title: String, content: LinearLayout): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = boxDrawable(C_SURFACE, C_BORDER, 6)
            setPadding(dp(11), dp(10), dp(11), dp(10))
        }
        val t = TextView(this).apply {
            text = title
            setTextColor(C_TEXT)
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(t)
        card.addView(content)
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }
        return card
    }

    private fun renderHostHeader() {
        val h = activeHost()
        if (h == null) {
            hostBtn.text = "+ Add VPS ▾"
            hostMetaTv.text = "No VPS configured yet"
            statusPill.text = "● Unconfigured"
            statusPill.setTextColor(C_MUTED)
        } else {
            hostBtn.text = "${h.name} ▾"
            hostMetaTv.text = "${h.user}@${h.host}:${h.port} · ${h.authType}"
        }
    }

    private fun restartPollTimer() {
        ui.removeCallbacks(pollRunnable)
        if (pollMs > 0L) {
            ui.postDelayed(pollRunnable, pollMs)
        }
    }

    private fun pollOnce() {
        val h = activeHost() ?: return
        if (isPolling) return
        isPolling = true
        Thread {
            val snap = ssh.pollMetrics(h)
            ui.post {
                isPolling = false
                if (activeHost()?.id == h.id) {
                    applySnapshot(h, snap)
                }
            }
        }.start()
    }

    private fun applySnapshot(h: VpsHost, s: HostSnapshot) {
        lastSnapshot = s
        if (!s.online) {
            statusPill.text = "■ Offline"
            statusPill.setTextColor(C_CRIT)
            errBanner.visibility = View.VISIBLE
            errBanner.text = s.error.ifBlank { "Unable to reach ${h.host}" }
            renderCharts()
            return
        }

        errBanner.visibility = View.GONE
        statusPill.text = "● Online · ${s.latencyMs} ms"
        statusPill.setTextColor(C_GOOD)
        hostMetaTv.text = "${h.user}@${h.host}:${h.port} · ${s.osName} · ${s.cores} cores · up ${Fmt.uptime(s.uptimeSec)}"

        // CPU KPI
        kpiCpuVal.text = String.format(Locale.US, "%.1f%%", s.cpuTotal)
        kpiCpuSub.text = "user ${s.cpuUser}% · sys ${s.cpuSys}% · io ${s.cpuIowait}%"
        setKpiStatus(kpiCpuBadge, if (s.cpuTotal >= 90f) 2 else if (s.cpuTotal >= 75f) 1 else 0)

        // Mem KPI
        kpiMemVal.text = String.format(Locale.US, "%.1f%%", s.memPct)
        kpiMemSub.text = "${Fmt.bytes(s.memUsedBytes)} / ${Fmt.bytes(s.memTotalBytes)}"
        setKpiStatus(kpiMemBadge, if (s.memPct >= 92f) 2 else if (s.memPct >= 80f) 1 else 0)

        // Load KPI
        val ratio = s.load1 / s.cores.coerceAtLeast(1)
        kpiLoadVal.text = String.format(Locale.US, "%.2f", s.load1)
        kpiLoadSub.text = String.format(Locale.US, "5m %.2f · 15m %.2f (%d cores)", s.load5, s.load15, s.cores)
        setKpiStatus(kpiLoadBadge, if (ratio >= 1.5f) 2 else if (ratio >= 0.9f) 1 else 0)

        // Net KPI
        kpiNetVal.text = Fmt.rate(s.rxBps + s.txBps)
        kpiNetSub.text = "RX ${Fmt.rate(s.rxBps)} · TX ${Fmt.rate(s.txBps)}"
        kpiNetBadge.text = "● ${s.ifaceCount} iface"
        kpiNetBadge.setTextColor(C_GOOD)

        renderCharts()

        // Disks
        diskBox.removeAllViews()
        for (d in s.disks) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val mnt = makeLabel(d.mount, C_TEXT, 12f).apply {
                setTypeface(Typeface.MONOSPACE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val stat = makeLabel("${Fmt.bytes(d.usedBytes)} / ${Fmt.bytes(d.totalBytes)} (${d.usedPct.toInt()}%)", C_MUTED, 11f)
            top.addView(mnt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            top.addView(stat)

            val track = LinearLayout(this).apply {
                background = boxDrawable(C_SURFACE2, 0x00000000, 4)
            }
            val fillColor = when {
                d.usedPct >= 95f -> C_CRIT
                d.usedPct >= 85f -> C_SERIOUS
                d.usedPct >= 75f -> C_WARN
                else -> C_BLUE
            }
            val pct = (d.usedPct / 100f).coerceIn(0.02f, 1f)
            val fill = View(this).apply { background = boxDrawable(fillColor, 0x00000000, 4) }
            track.addView(fill, LinearLayout.LayoutParams(0, dp(8), pct))
            if (pct < 1f) {
                track.addView(View(this), LinearLayout.LayoutParams(0, dp(8), 1f - pct))
            }
            row.addView(top)
            row.addView(track, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply { topMargin = dp(4) })
            diskBox.addView(row)
        }

        // Processes
        procBox.removeAllViews()
        for (p in s.procs.take(10)) {
            val tv = TextView(this).apply {
                text = String.format(Locale.US, "%-6s %-16s %5s%% %5s%% %s", p.pid, p.command.take(16), p.cpu, p.mem, p.state)
                setTextColor(C_TEXT)
                setTypeface(Typeface.MONOSPACE)
                textSize = 11f
                setPadding(0, dp(3), 0, dp(3))
            }
            procBox.addView(tv)
        }

        // Ports
        portBox.removeAllViews()
        for (line in s.ports.take(12)) {
            val tv = TextView(this).apply {
                text = line
                setTextColor(C_MUTED)
                setTypeface(Typeface.MONOSPACE)
                textSize = 11f
                background = boxDrawable(C_BG, C_BORDER, 4)
                setPadding(dp(7), dp(5), dp(7), dp(5))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            portBox.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            })
        }
    }

    private fun setKpiStatus(badge: TextView, level: Int) {
        when (level) {
            2 -> { badge.text = "■ High"; badge.setTextColor(C_CRIT) }
            1 -> { badge.text = "▲ Busy"; badge.setTextColor(C_WARN) }
            else -> { badge.text = "● Normal"; badge.setTextColor(C_GOOD) }
        }
    }

    private fun renderCharts() {
        val h = activeHost() ?: return
        val raw = ssh.history[h.id]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        val pts = if (windowSec > 0) {
            val cutoff = System.currentTimeMillis() / 1000.0 - windowSec
            val f = raw.filter { it.tsSec >= cutoff }
            if (f.isNotEmpty()) f else raw.takeLast(2)
        } else raw

        chartCpu.setChartData(
            pts,
            listOf(
                ChartSeries("Total", C_BLUE) { it.cpuPct },
                ChartSeries("User", C_AQUA) { it.cpuUser },
                ChartSeries("IOWait", C_ORANGE) { it.cpuIowait },
            ),
            yMaxFixed = 100f,
            unit = "%",
        )
        chartMem.setChartData(
            pts,
            listOf(ChartSeries("Mem", C_BLUE) { it.memPct }),
            yMaxFixed = 100f,
            unit = "%",
        )
        chartNet.setChartData(
            pts,
            listOf(
                ChartSeries("RX", C_BLUE) { it.netRxBps / 1024f },
                ChartSeries("TX", C_ORANGE) { it.netTxBps / 1024f },
            ),
            yMaxFixed = null,
            unit = " KB/s",
            formatter = { if (it >= 100f) "${it.toInt()}" else String.format(Locale.US, "%.1f", it) },
        )
    }

    // --- SSH Terminal Session ---

    private fun connectShell() {
        val h = activeHost() ?: return
        disconnectShell()
        ansi.clear()
        sshOutputTv.text = "Connecting to ${h.user}@${h.host}:${h.port}…\n"
        sshBadge.text = "Connecting…"
        sshBadge.setTextColor(C_WARN)

        bgPool.execute {
            try {
                val sh = ssh.openShell(
                    h,
                    cols = 80,
                    rows = 24,
                    onData = { chunk ->
                        ansi.append(chunk)
                        if (!sshFlushScheduled) {
                            sshFlushScheduled = true
                            ui.postDelayed(sshFlushRunnable, 32L)
                        }
                    },
                    onClosed = { err ->
                        ui.post {
                            activeShell = null
                            sshBadge.text = if (err != null) "Closed ($err)" else "Disconnected"
                            sshBadge.setTextColor(C_MUTED)
                        }
                    },
                )
                ui.post {
                    activeShell = sh
                    sshBadge.text = "Connected (${h.name})"
                    sshBadge.setTextColor(C_GOOD)
                }
            } catch (t: Throwable) {
                ui.post {
                    sshBadge.text = "Error"
                    sshBadge.setTextColor(C_CRIT)
                    sshOutputTv.append("\n[SSH error: ${t.message}]\n")
                }
            }
        }
    }

    private fun disconnectShell() {
        activeShell?.close()
        activeShell = null
        sshBadge.text = "Disconnected"
        sshBadge.setTextColor(C_MUTED)
    }

    // --- Task Runner ---

    private fun renderTaskPresets() {
        taskPresetsRow.removeAllViews()
        for (t in tasks) {
            val btn = TextView(this).apply {
                text = t.name
                setTextColor(C_TEXT)
                textSize = 12f
                background = boxDrawable(C_SURFACE, C_BORDER_STRONG, 5)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                setOnClickListener {
                    taskCmdEt.setText(t.cmd)
                    runOneShotTask(t.cmd)
                }
            }
            taskPresetsRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun renderTaskHistory() {
        val h = activeHost() ?: return
        taskHistBox.removeAllViews()
        for (rec in store.loadHistory(h.id).take(12)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = boxDrawable(C_SURFACE, C_BORDER, 5)
                setPadding(dp(9), dp(7), dp(9), dp(7))
                setOnClickListener {
                    taskCmdEt.setText(rec.cmd)
                    showExecOutput(rec)
                }
            }
            val cmdTv = makeLabel(rec.cmd, C_TEXT, 11.5f).apply {
                setTypeface(Typeface.MONOSPACE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val badge = makeLabel("${rec.exitCode} · ${rec.durationMs}ms", if (rec.exitCode == 0) C_GOOD else C_CRIT, 11f).apply {
                setTypeface(Typeface.MONOSPACE)
            }
            row.addView(cmdTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            row.addView(badge)
            taskHistBox.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(5)
            })
        }
    }

    private fun showExecOutput(rec: ExecRecord) {
        taskExitTv.text = "exit ${rec.exitCode} · ${rec.durationMs} ms"
        taskExitTv.setTextColor(if (rec.exitCode == 0) C_GOOD else C_CRIT)
        val txt = buildString {
            if (rec.stdout.isNotBlank()) append(rec.stdout.trimEnd())
            if (rec.stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("[stderr]\n").append(rec.stderr.trimEnd())
            }
        }
        taskOutTv.text = txt.ifEmpty { "(no output)" }
    }

    private fun runOneShotTask(rawCmd: String) {
        val cmd = rawCmd.trim()
        val h = activeHost() ?: return
        if (cmd.isEmpty()) return
        taskExitTv.text = "Running…"
        taskExitTv.setTextColor(C_WARN)
        taskOutTv.text = "Executing on ${h.host}…"

        Thread {
            val rec = try {
                ssh.execCommand(h, cmd, 30_000)
            } catch (t: Throwable) {
                ExecRecord("${System.currentTimeMillis()}", System.currentTimeMillis(), h.id, cmd, -1, 0L, "", t.message ?: "Error")
            }
            store.appendHistory(rec)
            ui.post {
                showExecOutput(rec)
                renderTaskHistory()
            }
        }.start()
    }

    // --- Host Manager Dialogs ---

    private fun showHostPickerDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(6))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("VPS Servers & Account")
            .setView(box)
            .setPositiveButton("+ Add VPS") { _, _ -> showHostFormDialog(null) }
            .setNegativeButton("Close", null)
            .create()

        currentUser?.let { u ->
            val accRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = boxDrawable(C_SURFACE2, C_BORDER_STRONG, 6)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val accInfo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            accInfo.addView(makeLabel("Account: ${u.username}", C_TEXT, 12.5f).apply { setTypeface(Typeface.DEFAULT_BOLD) })
            accInfo.addView(makeLabel(u.email, C_MUTED, 11f))
            val outBtn = makeSmallBtn("Logout", C_SURFACE, C_CRIT) {
                dlg.dismiss()
                performLogout()
            }
            accRow.addView(accInfo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            accRow.addView(outBtn)
            box.addView(accRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        if (hosts.isEmpty()) {
            box.addView(makeLabel("No VPS configured. Tap '+ Add VPS' below.", C_MUTED, 13f))
        } else {
            for (h in hosts) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = boxDrawable(if (h.id == activeHostId) C_SURFACE2 else C_SURFACE, C_BORDER, 6)
                    setPadding(dp(10), dp(9), dp(10), dp(9))
                }
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setOnClickListener {
                        activeHostId = h.id
                        lastSnapshot = null
                        agentScannedHostId = null
                        detectedAgents = emptyList()
                        agentUseApiKeyOverride = false
                        pendingApproval = null
                        disconnectShell()
                        renderHostHeader()
                        renderTaskHistory()
                        loadHostChat()
                        pollOnce()
                        if (activeTab == 3) scanVpsAgents()
                        dlg.dismiss()
                    }
                }
                info.addView(makeLabel(h.name, C_TEXT, 13.5f).apply { setTypeface(Typeface.DEFAULT_BOLD) })
                info.addView(makeLabel("${h.user}@${h.host}:${h.port}", C_MUTED, 11f).apply { setTypeface(Typeface.MONOSPACE) })
                val editBtn = makeSmallBtn("Edit", C_SURFACE2, C_TEXT) {
                    dlg.dismiss()
                    showHostFormDialog(h)
                }
                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                row.addView(editBtn)
                box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
            }
        }
        dlg.show()
    }

    private fun showHostFormDialog(editing: VpsHost?) {
        val scroll = ScrollView(this)
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        fun field(label: String, initial: String, inputTypeVal: Int = InputType.TYPE_CLASS_TEXT): EditText {
            form.addView(makeLabel(label, C_MUTED, 11.5f))
            val et = EditText(this).apply {
                setText(initial)
                setTextColor(C_TEXT)
                textSize = 13.5f
                inputType = inputTypeVal
            }
            form.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            return et
        }

        val nameEt = field("Display Name", editing?.name ?: "")
        val hostEt = field("Host / IP", editing?.host ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val portEt = field("Port", "${editing?.port ?: 22}", InputType.TYPE_CLASS_NUMBER)
        val userEt = field("SSH Username", editing?.user ?: "root", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)

        val authRg = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbPw = RadioButton(this).apply { text = "Password"; id = View.generateViewId() }
        val rbKey = RadioButton(this).apply { text = "Private Key"; id = View.generateViewId() }
        authRg.addView(rbPw)
        authRg.addView(rbKey)
        form.addView(makeLabel("Authentication", C_MUTED, 11.5f))
        form.addView(authRg)

        val pwEt = field("Password", editing?.password ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val keyEt = field("Private Key (PEM / OpenSSH)", editing?.privateKeyPem ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        val pickBtn = Button(this).apply {
            text = "Load Private Key File"
            setOnClickListener {
                keyInputTarget = keyEt
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(intent, REQ_PICK_KEY)
            }
        }
        form.addView(pickBtn)
        val passEt = field("Key Passphrase (optional)", editing?.passphrase ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        val testTv = makeLabel("", C_MUTED, 11.5f).apply {
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, dp(6), 0, 0)
        }
        form.addView(testTv)

        fun syncVis(isKey: Boolean) {
            pwEt.visibility = if (isKey) View.GONE else View.VISIBLE
            keyEt.visibility = if (isKey) View.VISIBLE else View.GONE
            pickBtn.visibility = if (isKey) View.VISIBLE else View.GONE
            passEt.visibility = if (isKey) View.VISIBLE else View.GONE
        }

        val initKey = editing?.authType == "key"
        authRg.check(if (initKey) rbKey.id else rbPw.id)
        syncVis(initKey)
        authRg.setOnCheckedChangeListener { _, checkedId -> syncVis(checkedId == rbKey.id) }

        scroll.addView(form)

        fun collectHost(): VpsHost? {
            val hAddr = hostEt.text.toString().trim()
            val uName = userEt.text.toString().trim()
            val port = portEt.text.toString().trim().toIntOrNull() ?: 22
            if (hAddr.isEmpty() || uName.isEmpty() || port !in 1..65535) {
                testTv.text = "Invalid host, user, or port"
                testTv.setTextColor(C_CRIT)
                return null
            }
            return VpsHost(
                id = editing?.id ?: UUID.randomUUID().toString().take(10),
                name = nameEt.text.toString().trim().ifEmpty { "$uName@$hAddr" },
                host = hAddr,
                port = port,
                user = uName,
                authType = if (authRg.checkedRadioButtonId == rbKey.id) "key" else "password",
                password = pwEt.text.toString(),
                privateKeyPem = keyEt.text.toString().trim(),
                passphrase = passEt.text.toString(),
            )
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (editing == null) "Add VPS Host" else "Edit ${editing.name}")
            .setView(scroll)
            .setPositiveButton("Save", null)
            .setNeutralButton("Test", null)
        if (editing != null) {
            builder.setNegativeButton("Delete") { _, _ ->
                hosts.removeAll { it.id == editing.id }
                store.saveHosts(hosts)
                ssh.invalidate(editing.id)
                if (activeHostId == editing.id) activeHostId = hosts.firstOrNull()?.id
                renderHostHeader()
                pollOnce()
            }
        } else {
            builder.setNegativeButton("Cancel", null)
        }

        val dlg = builder.create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val hObj = collectHost() ?: return@setOnClickListener
                val idx = hosts.indexOfFirst { it.id == hObj.id }
                if (idx >= 0) hosts[idx] = hObj else hosts.add(hObj)
                store.saveHosts(hosts)
                ssh.invalidate(hObj.id)
                activeHostId = hObj.id
                renderHostHeader()
                renderTaskHistory()
                pollOnce()
                dlg.dismiss()
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val hObj = collectHost() ?: return@setOnClickListener
                testTv.text = "Testing SSH handshake…"
                testTv.setTextColor(C_WARN)
                Thread {
                    val res = ssh.testConnection(hObj)
                    ui.post {
                        res.onSuccess { (ms, out) ->
                            testTv.text = "Connected in ${ms}ms: $out"
                            testTv.setTextColor(C_GOOD)
                        }.onFailure { err ->
                            testTv.text = "Failed: ${err.message}"
                            testTv.setTextColor(C_CRIT)
                        }
                    }
                }.start()
            }
        }
        dlg.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_KEY && resultCode == RESULT_OK) {
            val uri: Uri = data?.data ?: return
            runCatching {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.onSuccess { content ->
                if (!content.isNullOrBlank()) {
                    keyInputTarget?.setText(content.trim())
                    Toast.makeText(this, "Private key loaded", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
