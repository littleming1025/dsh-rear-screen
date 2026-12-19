package dev.dshrear.monitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Control panel: engine connection, session pinning, service and rear-display control. */
class MainActivity : AppCompatActivity() {

    companion object {
        /** Fire auto-discovery from adb: `am start -n dev.dshrear.monitor/.MainActivity -a dev.dshrear.monitor.DISCOVER`. */
        const val ACTION_DISCOVER = "dev.dshrear.monitor.DISCOVER"
        /** Connect headlessly from adb: `am start -n dev.dshrear.monitor/.MainActivity -a dev.dshrear.monitor.CONNECT --es url <base> [--es secret <secret>] [--es token <token>]`. */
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
    }

    private lateinit var prefs: Prefs
    private lateinit var etUrl: EditText
    private lateinit var etToken: EditText
    private lateinit var etSecret: EditText
    private lateinit var statusView: TextView
    private lateinit var sessionSpinner: Spinner
    private lateinit var logScroll: ScrollView
    private lateinit var logView: TextView

    private var sessions: List<SessionSummary> = emptyList()
    private lateinit var engineToggle: Button

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        android.util.Log.d("dsh-rear", "onCreate: action=${intent?.action}")

        etUrl = findViewById(R.id.etUrl)
        etToken = findViewById(R.id.etToken)
        etSecret = findViewById(R.id.etSecret)
        statusView = findViewById(R.id.statusView)
        sessionSpinner = findViewById(R.id.sessionSpinner)
        logScroll = findViewById(R.id.logScroll)
        logView = findViewById(R.id.logView)
        engineToggle = findViewById(R.id.btnEngineToggle)
        updateEngineToggle()
        // One tap flips between the phone and PC engines (icon + session together),
        // replacing the old dropdown that was easy to misconfigure.
        engineToggle.setOnClickListener {
            EngineSwitcher.toggle(lifecycleScope, this) { ok, msg ->
                toast(msg)
                updateEngineToggle()
                if (ok) {
                    // Keep the manual fields in sync with the engine we switched to.
                    etUrl.setText(prefs.baseUrl)
                    etSecret.setText(prefs.secret)
                }
            }
        }

        etUrl.setText(prefs.baseUrl)
        etToken.setText(prefs.launchToken)
        etSecret.setText(prefs.secret)

        findViewById<Button>(R.id.btnConnect).setOnClickListener { onConnectClick() }
        findViewById<Button>(R.id.btnDiscover).setOnClickListener { onDiscoverClick() }
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            MonitorService.start(this)
            toast("监控服务已启动")
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            MonitorService.stop(this)
            RearMonitor.stop()
            toast("监控服务已停止")
        }
        findViewById<Button>(R.id.btnRear).setOnClickListener { openRearScreen() }
        findViewById<Button>(R.id.btnCalibrate).setOnClickListener { openCalibration() }
        findViewById<Button>(R.id.btnPreview).setOnClickListener {
            // Preview stays on the main screen ( RearScreenActivity skips the
            // display-1 move when the `preview` extra is set).
            startActivity(Intent(this, RearScreenActivity::class.java)
                .putExtra("preview", true))
        }
        findViewById<Button>(R.id.btnPin).setOnClickListener {
            val sel = sessions.getOrNull(sessionSpinner.selectedItemPosition)
            val current = prefs.pinnedSessionId
            val newPin = if (sel != null && sel.sessionId == current) null else sel?.sessionId
            prefs.pinnedSessionId = newPin ?: ""
            RearMonitor.pinSession(newPin)
            toast(if (newPin == null) "已取消固定" else "已固定: ${sel?.title ?: newPin}")
        }

        // Diagnostic-log controls: master on/off switch + wipe the log files.
        val swVerbose = findViewById<SwitchCompat>(R.id.swVerboseLogs)
        swVerbose.isChecked = prefs.verboseLogs
        swVerbose.setOnCheckedChangeListener { _, checked ->
            prefs.verboseLogs = checked
        }
        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            RearMonitor.clearLogs(this)
            logView.text = ""
            toast("日志已清理")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Mirror monitor state into the panel.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RearMonitor.state.collect { renderPanel(it) }
            }
        }

        handleActionIntent(intent)

        // Plain launch (icon tap) or rear-screen launch: bring the monitor up
        // automatically when a saved engine is configured, so the dashboard is live
        // without an extra tap. CONNECT/DISCOVER/MONITOR manage their own connection.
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
        android.util.Log.d("dsh-rear", "onNewIntent: action=${intent.action}")
        handleActionIntent(intent)
    }

    /** Handle adb-triggered intents (DISCOVER / CONNECT with url/secret/token extras). */
    private fun handleActionIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_DISCOVER -> onDiscoverClick()
            ACTION_CONNECT -> {
                val u = intent.getStringExtra("url")?.trim()?.takeIf { it.isNotEmpty() }
                // `--es secret <value>` drops values that start with `-` (am's arg
                // parser treats them as flags), so also accept a base64url-encoded
                // secret via `--es secret_b64 <b64>`, which always survives.
                val s = intent.getStringExtra("secret")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: intent.getStringExtra("secret_b64")?.let { b64 ->
                        runCatching { String(java.util.Base64.getUrlDecoder().decode(b64), Charsets.UTF_8) }.getOrNull()
                    }?.trim()?.takeIf { it.isNotEmpty() }
                val t = intent.getStringExtra("token")?.trim()?.takeIf { it.isNotEmpty() }
                dlog("CONNECT intent: url=$u secret=${s?.take(4)}…(len=${s?.length}) b64=${intent.hasExtra("secret_b64")} token=${t != null}")
                if (u != null) {
                    etUrl.setText(u)
                    if (s != null) etSecret.setText(s)
                    if (t != null) etToken.setText(t)
                    connect(u, t, s)
                } else {
                    dlog("CONNECT intent without url extra")
                }
            }
            ACTION_MONITOR -> {
                MonitorService.start(this)
                dlog("MONITOR intent: 监控服务已启动")
            }
            ACTION_OPEN_REAR -> openRearScreen()
            ACTION_CALIBRATE -> openCalibration()
        }
    }

    private fun renderPanel(s: RearUiState) {
        statusView.text = buildString {
            append(s.conn)
            if (s.connected && s.selectedSessionId != null) {
                append(" · ")
                append(if (s.running) "运行中" else "空闲")
            }
            if (s.approval != null) append(" · ⚠️ 有审批待处理")
            if (s.question != null) append(" · ❓ 有提问待回答")
        }
        val pinned = s.pinnedSessionId
        if (s.sessions != sessions || pinned != prefs.pinnedSessionId) {
            sessions = s.sessions
            refreshSpinner(pinned)
        }
    }

    private fun refreshSpinner(pinned: String?) {
        val labels = sessions.map { s ->
            val t = s.title ?: s.sessionId.take(10)
            val marker = when {
                s.sessionId == pinned -> "📌 "
                s.running -> "▶ "
                else -> ""
            }
            marker + t
        }
        sessionSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        val idx = sessions.indexOfFirst { it.sessionId == pinned }
        if (idx >= 0) sessionSpinner.setSelection(idx)
    }

    private fun updateEngineToggle() {
        val icon = EngineSwitcher.currentIcon(prefs)
        val label = EngineSwitcher.currentLabel(prefs)
        engineToggle.text = "$icon 当前：$label · 点按切换"
    }

    // -----------------------------------------------------------------------
    // Connect
    // -----------------------------------------------------------------------

    private fun onConnectClick() {
        val url = etUrl.text.toString().trim()
        val token = etToken.text.toString().trim()
        val secret = etSecret.text.toString().trim()
        if (url.isEmpty()) {
            toast("请输入引擎地址，例如 http://127.0.0.1:3080")
            return
        }
        when {
            secret.isNotEmpty() -> connect(url, null, secret)
            token.isNotEmpty() -> connect(url, token, null)
            else -> connect(url, null, null)
        }
    }

    private fun connect(baseUrl: String, token: String?, secret: String?) {
        statusView.text = "连接中…"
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
                        updateEngineToggle()
                    }
                    else -> {
                        val cookie = prefs.cookieHeader()
                        if (cookie == null) {
                            dlog("没有可用凭证：请输入 token 或使用自动发现")
                            statusView.text = "缺少凭证"
                            return@launch
                        }
                        // Cookie names are hashed from the authority; a cookie signed
                        // for another host:port is silently rejected (401) by the engine.
                        val targetAuthority = EngineAuth.authorityOf(baseUrl)
                        if (prefs.cookieAuthority.isNotEmpty() && prefs.cookieAuthority != targetAuthority) {
                            dlog("已存 cookie 属于 ${prefs.cookieAuthority}，与 $targetAuthority 不符：请重新输入 token/secret")
                            statusView.text = "凭证与地址不符（存的是 ${prefs.cookieAuthority}）"
                            return@launch
                        }
                        probe.cookieHeader = cookie
                        probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                        dlog("已保存 cookie 认证通过")
                    }
                }
                etUrl.setText(baseUrl)
                statusView.text = "连接成功"
                MonitorService.start(this@MainActivity)
            } catch (e: Exception) {
                dlog("连接失败: ${e.message}")
                statusView.text = "连接失败: ${e.message}"
            }
        }
    }

    // -----------------------------------------------------------------------
    // Root auto-discovery
    // -----------------------------------------------------------------------

    private fun onDiscoverClick() {
        statusView.text = "正在通过 root 发现引擎…"
        dlog("discovery: start")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (!Root.available()) {
                    dlog("discovery: root unavailable")
                    withContext(Dispatchers.Main) {
                        statusView.text = "root 不可用"
                        dlog("root 不可用，请手动输入地址和 token")
                    }
                    return@launch
                }
                val pkgs = Root.dshPackages(packageName)
                dlog("discovery: candidate packages = $pkgs")
                dlog("候选包: ${pkgs.joinToString(", ").ifBlank { "（无）" }}")
                if (pkgs.isEmpty()) {
                    withContext(Dispatchers.Main) { statusView.text = "未找到 DSH Go" }
                    return@launch
                }
                val idz = Root.exec("id -Z 2>&1; echo RC=$?", 10)
                dlog("discovery: su context: ${idz?.output?.trim()?.take(120)}")
                for (pkg in pkgs) {
                    val ls1 = Root.exec("ls -ld /data/data/$pkg 2>&1", 10)
                    dlog("discovery: ls -ld pkg: rc=${ls1?.code} out='${ls1?.output?.trim()?.take(150)}'")
                    val ls2 = Root.exec("ls /data/data/$pkg 2>&1 | head -5", 10)
                    dlog("discovery: ls pkg: rc=${ls2?.code} out='${ls2?.output?.trim()?.take(200)}'")
                    val credPath = Root.findCredentialsFile(pkg) { msg -> dlog("discovery: $msg") }
                    dlog("discovery: $pkg credentials = $credPath")
                    if (credPath == null) continue
                    val yaml = Root.readFile(credPath) ?: continue
                    val secret = EngineAuth.extractSecret(yaml)
                    dlog("discovery: secret found = ${secret?.take(6)}…")
                    if (secret == null) continue
                    dlog("找到凭证: $credPath")
                    val uid = Root.packageUid(pkg)
                    dlog("discovery: $pkg uid = $uid")
                    val ports = Root.listeningPorts(uid)
                    dlog("discovery: listening ports = $ports")
                    dlog("监听端口: ${ports.joinToString(", ").ifBlank { "（无）" }}")
                    for (port in ports) {
                        val base = "http://127.0.0.1:$port"
                        val authority = "127.0.0.1:$port"
                        val value = EngineAuth.signCookie(secret, authority)
                        val probe = EngineClient(lifecycleScope, {}, connectTimeoutSec = 2, readTimeoutSec = 3)
                        probe.baseUrl = base
                        probe.cookieHeader = "${EngineAuth.cookieName(authority)}=$value"
                        try {
                            val count = probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                                .optJSONArray("items")?.length() ?: 0
                            dlog("discovery: HIT $base (sessions=$count)")
                            dlog("引擎发现: $base（会话数=$count）")
                            withContext(Dispatchers.Main) {
                                etUrl.setText(base)
                                connect(base, null, secret)
                            }
                            return@launch
                        } catch (e: Exception) {
                            dlog("discovery: $base miss (${e.javaClass.simpleName}: ${e.message?.take(60)})")
                        }
                    }
                }
                dlog("discovery: no engine found")
                withContext(Dispatchers.Main) {
                    statusView.text = "未发现引擎，请手动配置"
                    dlog("自动发现未命中；可手动输入 URL 与 token")
                }
            } catch (e: Exception) {
                dlog("discovery: EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                withContext(Dispatchers.Main) {
                    statusView.text = "发现失败: ${e.message}"
                }
            }
        }
    }

    /** Log to logcat (tag dsh-rear) and to a file readable via adb, so failures are diagnosable headlessly. */
    private fun dlog(msg: String) {
        if (!prefs.verboseLogs) return
        android.util.Log.d("dsh-rear", msg)
        pushLog(msg)
        runCatching {
            val dir = getExternalFilesDir(null) ?: return@runCatching
            val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            java.io.File(dir, "discover.log").appendText("[$stamp] $msg\n", Charsets.UTF_8)
        }
    }

    // -----------------------------------------------------------------------
    // Rear display
    // -----------------------------------------------------------------------

    private fun openRearScreen() {
        // Debounce: a duplicate launch (intent redelivery) would relaunch the
        // singleTask activity and pull its task back from the rear display to
        // the launcher's display, undoing the move.
        val now = System.currentTimeMillis()
        if (now - lastRearLaunchAt < 3000) {
            dlog("背屏: 忽略重复启动请求")
            return
        }
        lastRearLaunchAt = now
        // The service posts the dashboard on display 1 with a rooted "am start --display 1"
        // (the manifest's miui.rear.policy=1 is what HyperOS allows). openRear also clears a
        // clean-exit flag and force-posts, so this button always brings the card back.
        MonitorService.openRear(this)
        dlog("背屏: 请求投放（服务以 root am start --display 1 投到 display1）")
        toast("正在发送到背屏…若背屏没亮，翻转手机点亮即可看到")
    }

    /** Launch the rear-screen camera-lens calibration overlay: the user positions two
     *  circles onto the physical lenses; the saved positions tell the dashboard where
     *  to avoid so every pixel around the lenses stays usable. */
    private fun openCalibration() {
        // Debounce like openRearScreen: repeated CALIBRATE intent deliveries (HyperOS
        // re-delivers, or the activity is re-created after the panel dozes) must not spawn
        // a storm of launches. Share the same throttle timestamp as openRearScreen.
        val now = System.currentTimeMillis()
        if (now - lastRearLaunchAt < 3000) {
            dlog("背屏: 忽略重复校准请求")
            return
        }
        lastRearLaunchAt = now
        // Service posts the dashboard on display 1 and jumps into lens calibration.
        MonitorService.calibrate(this)
        dlog("背屏: 请求校准（服务将在背屏看板上进入校准）")
        toast("校准：翻转手机点亮背屏，把圆圈对齐镜头后点「保存」")
    }

    private fun pushLog(line: String) {
        runOnUiThread {
            val stamped = "[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $line"
            logView.append(stamped + "\n")
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
