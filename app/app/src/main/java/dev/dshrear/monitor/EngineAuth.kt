package dev.dshrear.monitor

import android.util.Base64
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * DSH Host cookie authentication, mirroring `@deepseek-ai/dsh-host-authentication-token`:
 *
 * - cookie name: `dsh-auth-` + base64url(sha256(authority)), authority = `host:port`
 * - cookie value: `v1.<base64url(payloadJson)>.<base64url(HMAC-SHA256(secret, body))>`
 * - payload: {version:1, deviceKind, nonce, authority, issuedAt, expiresAt}
 * - secret: the `client-connection/browser-session` record of `$DSH_HOME/.credentials.yaml`
 *
 * Cookies live 30 days by default and survive engine restarts that keep the same home,
 * so a companion only needs the secret (or a one-time token login) to authenticate.
 */
object EngineAuth {

    fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun cookieName(authority: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(authority.toByteArray(Charsets.UTF_8))
        return "dsh-auth-" + b64url(digest)
    }

    /** Sign a browser-session cookie with the base64url-encoded 32-byte secret. */
    fun signCookie(secretB64: String, authority: String, deviceKind: String = "phone", maxAgeMs: Long = 30L * 86400_000): String {
        val secret = Base64.decode(secretB64, Base64.URL_SAFE)
        require(secret.size == 32) { "secret must decode to 32 bytes" }
        val now = System.currentTimeMillis()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val payload = JSONObject()
            .put("version", 1)
            .put("deviceKind", deviceKind)
            .put("nonce", b64url(nonce))
            .put("authority", authority)
            .put("issuedAt", now)
            .put("expiresAt", now + maxAgeMs)
        val body = b64url(payload.toString().toByteArray(Charsets.UTF_8))
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        val sig = b64url(mac.doFinal(body.toByteArray(Charsets.UTF_8)))
        return "v1.$body.$sig"
    }

    /** Parse the browser-session secret out of a .credentials.yaml file's text. */
    fun extractSecret(yamlText: String): String? {
        val m = Regex("client-connection/browser-session:[\\s\\S]*?secret:\\s*([A-Za-z0-9_-]+)").find(yamlText)
        return m?.groupValues?.getOrNull(1)
    }

    /** `host:port` authority of a base URL, as the Host sees it. */
    fun authorityOf(baseUrl: String): String {
        val u = URI(baseUrl)
        val host = u.host ?: throw IllegalArgumentException("no host in $baseUrl")
        val port = if (u.port != -1) u.port else if (u.scheme == "https") 443 else 80
        return "$host:$port"
    }

}
