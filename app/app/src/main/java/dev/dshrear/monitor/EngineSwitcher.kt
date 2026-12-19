package dev.dshrear.monitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Shared phone <-> PC engine switching. Both the main panel and the rear screen use
 * this so a single tap flips the monitored engine (and its icon/session together).
 *
 * Each engine's secret must have been saved at least once (see [Prefs.savedEngines]);
 * the toggle flips to whichever saved engine is not currently active.
 */
object EngineSwitcher {

    /** True when the app is currently pointed at the PC engine (adb-tunneled :14777). */
    fun isPc(prefs: Prefs): Boolean = prefs.baseUrl.contains("14777")

    /** Icon representing the engine the app is currently on. */
    fun currentIcon(prefs: Prefs): String = if (isPc(prefs)) "🖥" else "📱"

    fun currentLabel(prefs: Prefs): String = if (isPc(prefs)) "电脑引擎" else "手机引擎"

    /**
     * Switch to a specific saved engine: sign its cookie, verify it works, persist the
     * credentials, and restart the monitor so the session list / follow stream switch
     * over. [onDone] receives (success, message).
     */
    fun switchTo(scope: CoroutineScope, context: Context, target: String, onDone: (Boolean, String) -> Unit) {
        val prefs = Prefs(context)
        val secret = prefs.savedEngines()[target]
        if (secret.isNullOrBlank()) {
            onDone(false, "该引擎没有已保存的凭证")
            return
        }
        scope.launch {
            try {
                val authority = EngineAuth.authorityOf(target)
                val value = EngineAuth.signCookie(secret, authority)
                prefs.baseUrl = target
                prefs.secret = secret
                prefs.cookieName = EngineAuth.cookieName(authority)
                prefs.cookieValue = value
                prefs.cookieAuthority = authority
                val probe = EngineClient(scope, { })
                probe.baseUrl = target
                probe.cookieHeader = "${prefs.cookieName}=$value"
                val count = probe.rpc("session/list", JSONObject().put("_request", JSONObject()))
                    .optJSONArray("items")?.length() ?: 0
                prefs.saveEngine(target, secret)
                MonitorService.start(context) // RearMonitor.start() stops the old link first
                val name = if (target.contains("14777")) "电脑" else "手机"
                onDone(true, "已切换到${name}引擎（$count 个会话）")
            } catch (e: Exception) {
                onDone(false, "切换失败: ${e.message}")
            }
        }
    }

    /** Flip to the other saved engine (phone <-> PC) with one tap. */
    fun toggle(scope: CoroutineScope, context: Context, onDone: (Boolean, String) -> Unit) {
        val prefs = Prefs(context)
        val engines = prefs.savedEngines()
        val target = engines.keys.firstOrNull { it != prefs.baseUrl && !engines[it].isNullOrBlank() }
        if (target == null) {
            onDone(false, "另一个引擎还没保存凭证——请先各成功连接一次")
            return
        }
        switchTo(scope, context, target, onDone)
    }

    /** Forget a saved engine so it no longer shows up in the switcher / engine list. */
    fun removeEngine(context: Context, url: String) {
        Prefs(context).removeEngine(url)
    }
}
