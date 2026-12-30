package ir.sazgaran.chequescanner

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** خطایی که خود برنامه ویندوزی برگردانده (کلید نادرست، ساعت، نسخه قدیمی و ...). */
class ServerError(message: String) : Exception(message)

/**
 * ارتباط با ماژول «انتقال و واگذاری چک‌های صیادی» روی کامپیوتر.
 * کلید اتصال فقط یک بار با QR گرفته می‌شود و هیچ‌وقت روی شبکه فرستاده نمی‌شود؛
 * هر درخواست با HMAC-SHA256 آن امضا می‌شود (زمان + مسیر + بدنه).
 */
class Net(context: Context) {
    private val prefs = context.getSharedPreferences("pair", Context.MODE_PRIVATE)

    val paired: Boolean get() = token.isNotEmpty() && hosts.isNotEmpty()
    val serverName: String get() = prefs.getString("name", "") ?: ""
    private val token: String get() = prefs.getString("token", "") ?: ""
    private val port: Int get() = prefs.getInt("port", 8765)
    private val hosts: List<String>
        get() = (prefs.getString("hosts", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** متن QR اتصال: sazgaran-cheque://pair?h=ip1,ip2&p=8765&t=TOKEN&n=PC&v=1 */
    fun savePairing(raw: String): Boolean {
        val uri = Uri.parse(raw)
        val h = uri.getQueryParameter("h") ?: return false
        val t = uri.getQueryParameter("t") ?: return false
        val p = uri.getQueryParameter("p")?.toIntOrNull() ?: 8765
        if (h.isBlank() || t.isBlank()) return false
        prefs.edit()
            .putString("hosts", h)
            .putString("token", t)
            .putInt("port", p)
            .putString("name", uri.getQueryParameter("n") ?: "")
            .putString("good", "")
            .apply()
        return true
    }

    /** پاک کردن اتصال ذخیره‌شده (کلید، آدرس‌ها، نام کامپیوتر). */
    fun clear() {
        prefs.edit().clear().apply()
    }

    /** درخواست به برنامه ویندوزی؛ آدرس‌ها یکی‌یکی امتحان می‌شوند (کامپیوتر ممکن است چند کارت شبکه داشته باشد). */
    @Throws(IOException::class, ServerError::class)
    fun call(path: String, body: JSONObject? = null): JSONObject {
        if (!paired) throw ServerError("اول دکمه «اتصال» را بزنید و QR صفحه برنامه را اسکن کنید.")
        val good = prefs.getString("good", "") ?: ""
        val order = (listOf(good) + hosts).filter { it.isNotEmpty() }.distinct()
        var last: IOException? = null
        for (host in order) {
            try {
                val res = request(host, path, body)
                if (host != good) prefs.edit().putString("good", host).apply()
                return res
            } catch (e: IOException) {
                last = e
            }
        }
        throw IOException("به کامپیوتر وصل نشد. گوشی و کامپیوتر در یک شبکه باشند و اتصال موبایل در برنامه روشن باشد.", last)
    }

    private fun request(host: String, path: String, body: JSONObject?): JSONObject {
        val data = body?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val ts = System.currentTimeMillis().toString()
        val conn = URL("http://$host:$port$path").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 2500
            conn.readTimeout = 20000
            conn.useCaches = false
            conn.setRequestProperty("X-Ts", ts)
            conn.setRequestProperty("X-Sig", sign(ts, path, data))
            conn.setRequestProperty("X-App-Version", BuildConfig.VERSION_CODE.toString())
            conn.setRequestProperty("X-Device", Build.MODEL ?: "Android")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(data.size)
                conn.outputStream.use { it.write(data) }
            } else {
                conn.requestMethod = "GET"
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            if (code !in 200..299) {
                throw ServerError(json.optString("error").ifEmpty { "خطای برنامه ویندوزی (کد $code)" })
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun sign(ts: String, path: String, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update("$ts\n$path\n".toByteArray(Charsets.UTF_8))
        mac.update(data)
        return mac.doFinal().joinToString("") { "%02x".format(it) }
    }
}
