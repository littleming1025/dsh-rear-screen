package dev.dshrear.monitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Customer-facing control panel: a status hero, one primary action (project to the
 * rear display), a friendly connection guide, and a small settings list. All the
 * developer-era plumbing (raw URL/token/secret fields, manual start/stop, session
 * pinning, on-screen logs, main-screen preview) has been moved out of the main flow.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** Fire auto-discovery from adb: `am start -n dev.dshrear.monitor/.MainActivity -a dev.dshrear.monitor.DISCOVER`. */
        const val ACTION_DISCOVER = "dev.dshrear.monitor.DISCOVER"
        /** Connect headlessly from adb: `-a dev.dshrear.monitor.CONNECT --es url <base> [--es secret <secret>] [--es token <token>]`. */
        const val ACTION_CONNECT = "dev.dshrear.monitor.CONNECT"
        /** Start the monitor service from adb: `-a dev.dshrear.monitor.MONITOR`. */
        const val ACTION_MONITOR = "dev.dshrear.monitor.MONITOR"
        /** Send RearScreenActivity to the rear display from adb: `-a dev.dshrear.monitor.OPEN_REAR`. */
        const val ACTION_OPEN_REAR = "dev.dshrear.monitor.OPEN_REAR"
        /** Launch rear-screen camera-lens calibration from adb: `-a dev.dshrear.monitor.CALIBRATE`. */
        const val ACTION_CALIBRATE = "dev.dshrear.monitor.CALIBRATE"

        /** Static debounce across activity instances: HyperOS may redeliver the
         *  OPEN_REAR intent several times (and recreate the activity between
         *  deliveries), so an instance field would not stop the relaunch storm
         *  that pulls the rear task back to the main display. */
        @Volatile private var lastRearLaunchAt = 0L

        // Status-hero dot colors (match the rear-screen status ring vocabulary).
        private val C_GRAY = 0xFF546E7A.toInt()   // not connected
        private val C_BLUE = 0xFF4D6BFE.toInt()   // connected, running
        private val C_AMBER = 0xFFFFB020.toInt()  // waiting on approval / question
        private val C_GREEN = 0xFF00B578.toInt()  // connected, idle
    }

    private lateinit var prefs: Prefs

    // Status hero
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var engineChip: TextView
    private lateinit var sessionTitle: TextView
    private lateinit var runState: TextView

    // Connection guide
    private lateinit var connectGuide: LinearLayout
    private lateinit var advancedFields: LinearLayout
    private lateinit var btnAdvanced: TextView
    private lateinit var etUrl: EditText
    private lateinit var etSecret: EditText
    private lateinit var etToken: EditText
    private lateinit var connectStatus: TextView

    // Primary CTA
    private lateinit var btnRear: Button

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** The engine-management dialog, kept so delete/add can refresh or replace it. */
    private var engineDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        engineChip = findViewById(R.id.engineChip)
        sessionTitle = findViewById(R.id.sessionTitle)
        runState = findViewById(R.id.runState)
        connectGuide = findViewById(R.id.connectGuide)
        advancedFields = findViewById(R.id.advancedFields)
        btnAdvanced = findViewById(R.id.btnAdvanced)
        etUrl = findViewById(R.id.etUrl)
        etSecret = findViewById(R.id.etSecret)
        etToken = findViewById(R.id.etToken)
        connectStatus = findViewById(R.id.connectStatus)
        btnRear = findViewById(R.id.btnRear)

        etUrl.setText(prefs.baseUrl)
        etSecret.setText(prefs.secret)
        etToken.setText(prefs.launchToken)

        findViewById<Button>(R.id.btnDiscover).setOnClickListener { onDiscoverClick() }
        btnAdvanced.setOnClickListener { toggleAdvanced() }
        findViewById<Button>(R.id.btnConnect).setOnClickListener { onConnectClick() }
        btnRear.setOnClickListener { openRearScreen() }

        findViewById<LinearLayout>(R.id.rowCalibrate).setOnClickListener { openCalibration() }
        findViewById<LinearLayout>(R.id.rowEngines).setOnClickListener { showEngineManagement() }
        findViewById<LinearLayout>(R.id.rowAutoStart).setOnClickListener { showAutoStartHint() }
        findViewById<LinearLayout>(R.id.rowAbout).setOnClickListener { showAbout() }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RearMonitor.state.collect { renderPanel(it) }
            }
        }

        handleActionIntent(intent)

        // Auto-start the monitor when credentials already exist (no manual start button).
        when (intent?.action) {
            ACTION_CONNECT, ACTION_DISCOVER, ACTION_MONITOR -> Unit
            else -> {
                if (prefs.baseUrl.isNotEmpty() && prefs.cookieHeader() != null) {
                    MonitorService.start(this)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleActionIntent(intent)
    }

    private fun handleActionIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_DISCOVER -> onDiscoverClick()
            ACTION_CONNECT -> {
                val u = intent.getStringExtra("url")?.trim()?.takeIf { it.isNotEmpty() }
                val s = intent.getStringExtra("secret")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: intent.getStringExtra("secret_b64")?.let { b64 ->
                        runCatching { String(java.util.Base64.getUrlDecoder().decode(b64), Charsets.UTF_8) }.getOrNull()
                    }?.trim()?.takeIf { it.isNotEmpty() }
                val t = intent.getStringExtra("token")?.trim()?.takeIf { it.isNotEmpty() }
                if (u != null) {
                    etUrl.setText(u)
                    if (s != null) etSecret.setText(s)
                    if (t != null) etToken.setText(t)
                    connect(u, t, s)
                }
            }
            ACTION_MONITOR -> MonitorService.start(this)
            ACTION_OPEN_REAR -> openRearScreen()
            ACTION_CALIBRATE -> openCalibration()
        }
    }

    // ---------------------------------------------------------------- UI state

    private fun toggleAdvanced() {
        val showing = advancedFields.visibility == View.VISIBLE
        advancedFields.visibility = if (showing) View.GONE else View.VISIBLE
        btnAdvanced.text = if (showing) "手动添加引擎 ▾" else "手动添加引擎 ▴"
    }

    private fun renderPanel(s: RearUiState) {
        val dotColor = when {
            !s.connected -> C_GRAY
            s.approval != null || s.question != null -> C_AMBER
            s.running -> C_BLUE
            else -> C_GREEN
        }
        statusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        statusText.text = if (s.connected) "已连接" else "未连接"

        if (prefs.baseUrl.isNotEmpty()) {
            engineChip.visibility = View.VISIBLE
            engineChip.text = "${EngineSwitcher.currentIcon(prefs)} ${EngineSwitcher.currentLabel(prefs)}"
        } else {
            engineChip.visibility = View.GONE
        }

        if (!s.connected) {
            sessionTitle.text = "尚未连接引擎"
            runState.text = ""
        } else {
            val sel = s.sessions.firstOrNull { it.sessionId == s.selectedSessionId }
            sessionTitle.text = sel?.title
                ?: s.sessions.firstOrNull { it.running }?.title
                ?: "暂无会话"
            runState.text = buildString {
                append(if (s.running) "运行中" else "空闲")
                if (s.approval != null) append(" · ⚠️ 有审批待处理")
                if (s.question != null) append(" · ❓ 有提问待回答")
            }
        }

        // Swap the connection guide for the primary action once connected.
        connectGuide.visibility = if (s.connected) View.GONE else View.VISIBLE
        btnRear.visibility = if (s.connected) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------- Connection

    private fun onConnectClick() {
        val url = etUrl.text.toString().trim()
        val token = etToken.text.toString().trim()
        val secret = etSecret.text.toString().trim()
        if (url.isEmpty()) {
            connectStatus.text = "请输入引擎地址"
            return
        }
        when {
            secret.isNotEmpty() -> connect(url, null, secret)
            token.isNotEmpty() -> connect(url, token, null)
            else -> connect(url, null, null)
        }
    }

    private fun connect(baseUrl: String, token: String?, secret: String?) {
        connectStatus.text = "连接中…"
        lifecycleScope.launch {
            try {
                prefs.baseUrl = baseUrl
                val probe = EngineClient(lifecycleScope, { dlog(it) })
                probe.baseUrl = baseUrl
                when {
                    !token.isNullOrBlank() -> {
                        val (name, value) = probe.loginWithToken(token)
                        prefs.cookieName = name
                        prefs.cookieValue = value
                        prefs.launchToken = token
                        prefs.secret = ""
                        prefs.cookieAuthority = EngineAuth.authorityOf(baseUrl)
                        val count = probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                            .optJSONArray("items")?.length() ?: 0
                        dlog("登录成功（token 换取 cookie），会话数=$count")
                    }
                    !secret.isNullOrBlank() -> {
                        val authority = EngineAuth.authorityOf(baseUrl)
                        val value = EngineAuth.signCookie(secret, authority)
                        prefs.secret = secret
                        prefs.cookieName = EngineAuth.cookieName(authority)
                        prefs.cookieValue = value
                        prefs.cookieAuthority = authority
                        probe.cookieHeader = "${prefs.cookieName}=$value"
                        val count = probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                            .optJSONArray("items")?.length() ?: 0
                        dlog("自签 cookie 认证成功，会话数=$count")
                        prefs.saveEngine(baseUrl, secret)
                    }
                    else -> {
                        val cookie = prefs.cookieHeader()
                        if (cookie == null) {
                            dlog("没有可用凭证")
                            connectStatus.text = "缺少凭证"
                            return@launch
                        }
                        val targetAuthority = EngineAuth.authorityOf(baseUrl)
                        if (prefs.cookieAuthority.isNotEmpty() && prefs.cookieAuthority != targetAuthority) {
                            dlog("已存 cookie 与地址不符")
                            connectStatus.text = "凭证与地址不符，请重新输入"
                            return@launch
                        }
                        probe.cookieHeader = cookie
                        probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                        dlog("已保存 cookie 认证通过")
                    }
                }
                etUrl.setText(baseUrl)
                connectStatus.text = "连接成功"
                MonitorService.start(this@MainActivity)
            } catch (e: Exception) {
                dlog("连接失败: ${e.message}")
                connectStatus.text = "连接失败: ${e.message}"
            }
        }
    }

    /** Root-based auto-discovery of a phone-local DSH engine (no manual config). */
    private fun onDiscoverClick() {
        connectStatus.text = "正在通过 root 发现引擎…"
        dlog("discovery: start")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (!Root.available()) {
                    withContext(Dispatchers.Main) { connectStatus.text = "root 不可用，请手动添加引擎" }
                    return@launch
                }
                val pkgs = Root.dshPackages(packageName)
                if (pkgs.isEmpty()) {
                    withContext(Dispatchers.Main) { connectStatus.text = "未找到手机上的 DSH，请手动添加" }
                    return@launch
                }
                for (pkg in pkgs) {
                    val credPath = Root.findCredentialsFile(pkg) { msg -> dlog("discovery: $msg") } ?: continue
                    val yaml = Root.readFile(credPath) ?: continue
                    val secret = EngineAuth.extractSecret(yaml) ?: continue
                    val uid = Root.packageUid(pkg)
                    val ports = Root.listeningPorts(uid)
                    for (port in ports) {
                        val base = "http://127.0.0.1:$port"
                        val authority = "127.0.0.1:$port"
                        val value = EngineAuth.signCookie(secret, authority)
                        val probe = EngineClient(lifecycleScope, {}, connectTimeoutSec = 2, readTimeoutSec = 3)
                        probe.baseUrl = base
                        probe.cookieHeader = "${EngineAuth.cookieName(authority)}=$value"
                        try {
                            probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                            dlog("discovery: HIT $base")
                            withContext(Dispatchers.Main) {
                                etUrl.setText(base)
                                connect(base, null, secret)
                            }
                            return@launch
                        } catch (e: Exception) {
                            dlog("discovery: $base miss")
                        }
                    }
                }
                withContext(Dispatchers.Main) { connectStatus.text = "未发现引擎，请手动添加" }
            } catch (e: Exception) {
                dlog("discovery: EXCEPTION ${e.message}")
                withContext(Dispatchers.Main) { connectStatus.text = "发现失败: ${e.message}" }
            }
        }
    }

    // ---------------------------------------------------------------- Settings

    /** Saved-engine list as dark cards: tap to switch, long-press to delete, last row adds one. */
    private fun showEngineManagement() {
        engineDialog?.dismiss()
        val engines = prefs.savedEngines()
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        scroll.addView(container)

        for (url in engines.keys) {
            val row = layoutInflater.inflate(R.layout.item_engine, container, false)
            row.findViewById<TextView>(R.id.engineIcon).text = if (url.contains("14777")) "🖥" else "📱"
            row.findViewById<TextView>(R.id.engineLabel).text = url
            row.findViewById<TextView>(R.id.engineCurrent).text = if (url == prefs.baseUrl) "当前" else ""
            row.setOnClickListener {
                engineDialog?.dismiss()
                EngineSwitcher.switchTo(lifecycleScope, this, url) { _, msg -> toast(msg) }
            }
            row.setOnLongClickListener {
                confirmDeleteEngine(url)
                true
            }
            container.addView(row)
        }

        val addRow = layoutInflater.inflate(R.layout.item_engine, container, false)
        addRow.findViewById<TextView>(R.id.engineIcon).text = "➕"
        val addLabel = addRow.findViewById<TextView>(R.id.engineLabel)
        addLabel.text = "手动添加引擎"
        addLabel.setTextColor(ContextCompat.getColor(this, R.color.ds_blue))
        addRow.setOnClickListener {
            engineDialog?.dismiss()
            showAddEngineDialog()
        }
        container.addView(addRow)

        engineDialog = AlertDialog.Builder(this, R.style.ThemeOverlay_DshRear_Dialog)
            .setTitle("引擎管理")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .create()
        engineDialog?.show()
    }

    private fun confirmDeleteEngine(url: String) {
        AlertDialog.Builder(this, R.style.ThemeOverlay_DshRear_Dialog)
            .setTitle("删除引擎")
            .setMessage("移除 $url ？")
            .setPositiveButton("删除") { _, _ ->
                EngineSwitcher.removeEngine(this, url)
                toast("已删除")
                showEngineManagement() // rebuild the list so the removed row disappears
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAddEngineDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_add_engine, null)
        val urlField = view.findViewById<EditText>(R.id.etAddUrl)
        val secretField = view.findViewById<EditText>(R.id.etAddSecret)
        val tokenField = view.findViewById<EditText>(R.id.etAddToken)
        AlertDialog.Builder(this, R.style.ThemeOverlay_DshRear_Dialog)
            .setTitle("手动添加引擎")
            .setView(view)
            .setPositiveButton("连接") { _, _ ->
                val url = urlField.text.toString().trim()
                val secret = secretField.text.toString().trim()
                val token = tokenField.text.toString().trim()
                if (url.isEmpty()) {
                    toast("请输入引擎地址")
                } else when {
                    secret.isNotEmpty() -> connect(url, null, secret)
                    token.isNotEmpty() -> connect(url, token, null)
                    else -> toast("请填写 secret 或 token")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAutoStartHint() {
        AlertDialog.Builder(this, R.style.ThemeOverlay_DshRear_Dialog)
            .setTitle("后台保活与自启动")
            .setMessage(
                "HyperOS 会拦截后台的程序化启动。为保证背屏监控不被杀死：\n\n" +
                    "1. 手动点图标打开本应用；\n" +
                    "2. 到「设置 → 应用管理 → DSH 背屏助手 → 自启动」允许自启动；\n" +
                    "3. 建议在最近任务里下拉给本应用加锁。\n\n" +
                    "这样监控进程被杀后能自动恢复。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showAbout() {
        AlertDialog.Builder(this, R.style.ThemeOverlay_DshRear_Dialog)
            .setTitle("关于")
            .setMessage(
                "DSH 背屏助手 v0.1.0\n\n" +
                    "把 DeepSeek Harness（DSH）会话进度投到小米妙享背屏的伴生应用。\n" +
                    "通过 DSH 引擎官方协议取数、回审批，用 root 把界面投放到背屏，不修改 DSH 本身。\n\n" +
                    "适用于小米 17 Pro Max 等带背屏的 HyperOS 机型（需 root）。"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------------------------------------------------------------- Rear display

    private fun openRearScreen() {
        val now = System.currentTimeMillis()
        if (now - lastRearLaunchAt < 3000) {
            dlog("背屏: 忽略重复启动请求")
            return
        }
        lastRearLaunchAt = now
        MonitorService.openRear(this)
        dlog("背屏: 请求投放")
        toast("正在发送到背屏…若背屏没亮，翻转手机点亮即可看到")
    }

    private fun openCalibration() {
        val now = System.currentTimeMillis()
        if (now - lastRearLaunchAt < 3000) {
            dlog("背屏: 忽略重复校准请求")
            return
        }
        lastRearLaunchAt = now
        MonitorService.calibrate(this)
        dlog("背屏: 请求校准")
        toast("校准：翻转手机点亮背屏，把圆圈对齐镜头后点「保存」")
    }

    // ---------------------------------------------------------------- Helpers

    /** Headless diagnostic log (logcat + discover.log). No on-screen log anymore. */
    private fun dlog(msg: String) {
        if (!prefs.verboseLogs) return
        android.util.Log.d("dsh-rear", msg)
        runCatching {
            val dir = getExternalFilesDir(null) ?: return@runCatching
            val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            java.io.File(dir, "discover.log").appendText("[$stamp] $msg\n", Charsets.UTF_8)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}