package dev.dshrear.monitor

import android.content.Context

/** Simple preferences for engine connection settings. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("dsh-rear", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = sp.getString("base_url", "") ?: ""
        set(v) = sp.edit().putString("base_url", v.trim()).apply()

    var cookieName: String
        get() = sp.getString("cookie_name", "") ?: ""
        set(v) = sp.edit().putString("cookie_name", v).apply()

    var cookieValue: String
        get() = sp.getString("cookie_value", "") ?: ""
        set(v) = sp.edit().putString("cookie_value", v).apply()

    var launchToken: String
        get() = sp.getString("launch_token", "") ?: ""
        set(v) = sp.edit().putString("launch_token", v).apply()

    /** Base64url signing secret used for root-based auto cookie minting (may be empty). */
    var secret: String
        get() = sp.getString("secret", "") ?: ""
        set(v) = sp.edit().putString("secret", v).apply()

    var pinnedSessionId: String
        get() = sp.getString("pinned_session", "") ?: ""
        set(v) = sp.edit().putString("pinned_session", v).apply()

    /** Authority (host:port) the stored cookie was signed for; used to detect
     *  cookie/address mismatches (cookie names are hashed from the authority). */
    var cookieAuthority: String
        get() = sp.getString("cookie_authority", "") ?: ""
        set(v) = sp.edit().putString("cookie_authority", v).apply()

    /** Engines the user has connected to with a secret, as url -> secret. Lets the
     *  main panel switch between the phone-local engine and the PC engine with one
     *  tap instead of re-running discovery (which only finds the phone engine). */
    fun savedEngines(): Map<String, String> {
        val raw = sp.getString("saved_engines", null) ?: return emptyMap()
        return runCatching {
            val obj = org.json.JSONObject(raw)
            val keys = obj.keys()
            val map = LinkedHashMap<String, String>()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k, "")
            }
            map.filterValues { it.isNotEmpty() }
        }.getOrDefault(emptyMap())
    }

    fun saveEngine(url: String, secret: String) {
        if (url.isBlank() || secret.isBlank()) return
        val map = LinkedHashMap(savedEngines())
        map[url] = secret
        sp.edit().putString("saved_engines", org.json.JSONObject(map).toString()).apply()
    }

    /** Drop a saved engine (used by the engine-management list). */
    fun removeEngine(url: String) {
        val map = LinkedHashMap(savedEngines())
        map.remove(url)
        sp.edit().putString("saved_engines", org.json.JSONObject(map).toString()).apply()
    }

    /** Left inset in dp for the rear-screen camera cutout strip. The Xiaomi 17
     *  Pro Max rear panel reports a 296px-wide left cutout (=106dp @450dpi);
     *  the activity refines this at runtime from the real display cutout. */
    var cameraInsetDp: Int
        get() = sp.getInt("camera_inset_dp", 106)
        set(v) = sp.edit().putInt("camera_inset_dp", v).apply()

    /** Calibrated camera-lens avoid circles on the rear panel, as
     *  [cx1,cy1,r1,cx2,cy2,r2] in display pixels (976x596). Null until the user
     *  calibrates; the dashboard then falls back to the conservative cutout strip. */
    fun cameraCircles(): FloatArray? {
        val raw = sp.getString("camera_circles", null) ?: return null
        return runCatching {
            val arr = org.json.JSONArray(raw)
            if (arr.length() != 6) return@runCatching null
            FloatArray(6) { arr.getDouble(it).toFloat() }
        }.getOrNull()
    }

    fun saveCameraCircles(c: FloatArray) {
        val arr = org.json.JSONArray()
        for (v in c) arr.put(v.toDouble())
        sp.edit().putString("camera_circles", arr.toString()).apply()
    }

    fun clearCameraCircles() = sp.edit().remove("camera_circles").apply()

    /** Calibration nudge step in px (per arrow-button tap). User-adjustable 1..40. */
    var calibNudgeStep: Int
        get() = sp.getInt("calib_nudge_step", 3)
        set(v) = sp.edit().putInt("calib_nudge_step", v.coerceIn(1, 40)).apply()

    /** Calibration resize step in px (per －/＋ button tap). User-adjustable 1..40. */
    var calibResizeStep: Int
        get() = sp.getInt("calib_resize_step", 3)
        set(v) = sp.edit().putInt("calib_resize_step", v.coerceIn(1, 40)).apply()

    /** Master switch for diagnostic logging (monitor.log / discover.log / logcat /
     *  the on-screen log panel). When false the log helpers become no-ops, so a long
     *  run keeps appending nothing. Toggled from the main panel. */
    var verboseLogs: Boolean
        get() = sp.getBoolean("verbose_logs", true)
        set(v) = sp.edit().putBoolean("verbose_logs", v).apply()

    fun cookieHeader(): String? {
        val n = cookieName
        val v = cookieValue
        return if (n.isNotEmpty() && v.isNotEmpty()) "$n=$v" else null
    }

    /** Drop the pinned session (manual swipe switching overrides the pin). */
    fun clearPin() = sp.edit().remove("pinned_session").apply()
}
