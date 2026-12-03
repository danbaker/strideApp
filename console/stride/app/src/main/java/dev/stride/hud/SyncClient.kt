package dev.stride.hud

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Copies every recorded walk to a stride-sync web service, and brings them
 * back when this console's history is empty (after a factory reset or an app
 * reinstall wiped it).
 *
 * The console's own history stays the source the screens read; this is a
 * backup that also restores. Nothing here is on the path of a walk: a service
 * that is down, slow or unreachable only means the queue waits.
 *
 *  - Each walk [History] records is appended to a queue file and sent. A
 *    failure leaves it queued; the queue is retried every [RETRY_MIN] minutes
 *    and whenever another walk is added. The service ignores walks it already
 *    has, so sending one twice is harmless.
 *  - The first time a service is configured, every walk already on the
 *    console is queued once, so history from before sync existed goes too.
 *  - At startup, if the console has no walks at all, the service's walks are
 *    fetched and merged into [History].
 *
 * Address and key live in their own preferences, not in [Settings], so
 * "Reset every setting" does not cut the backup off. They are set over ADB
 * (`am start ... --es sync_url ... --es sync_key ...`, see MainActivity) so
 * nobody has to type a 43-character key on the console.
 *
 * All network and queue work happens on one background thread.
 */
class SyncClient(context: Context, private val history: History) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val queueFile = File(context.filesDir, "sync_queue.json")
    private val exec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "stride-sync").apply { isDaemon = true }
    }

    @Volatile private var queued = 0
    @Volatile private var lastOkAt = 0L
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var lastError = ""
    @Volatile private var lastRestored = -1
    @Volatile private var started = false

    fun url(): String = (prefs.getString(KEY_URL, "") ?: "").trim().trimEnd('/')
    private fun key(): String = (prefs.getString(KEY_KEY, "") ?: "").trim()
    fun configured(): Boolean = url().startsWith("http") && key().isNotEmpty()

    /** Begin: restore if empty, send what is waiting, then retry on a timer. */
    fun start() {
        if (started) return
        started = true
        exec.execute {
            queued = readQueue().length()
            restoreIfEmpty()
            backfillIfNeeded()
            flush()
            // Nothing to send still deserves a status line that says it works.
            if (configured() && lastOkAt == 0L && lastError.isEmpty()) test()
        }
        exec.scheduleWithFixedDelay({ flush() }, RETRY_MIN, RETRY_MIN, TimeUnit.MINUTES)
    }

    /** Set the address and/or key (null leaves one unchanged), then sync. */
    fun configure(url: String?, key: String?) {
        prefs.edit().apply {
            if (url != null) putString(KEY_URL, url.trim())
            if (key != null) putString(KEY_KEY, key.trim())
        }.apply()
        Log.i(TAG, "sync: configured ${url() .ifEmpty { "(no address)" }}, key ${if (key().isEmpty()) "not set" else "set"}")
        exec.execute {
            lastError = ""
            restoreIfEmpty()
            backfillIfNeeded()
            flush()
        }
    }

    /** A walk was just recorded: queue it and try to send. */
    fun walkRecorded(walk: History.Walk) {
        exec.execute {
            appendToQueue(listOf(walk.json()))
            flush()
        }
    }

    fun syncNow() = exec.execute { flush(force = true) }

    fun restoreNow() = exec.execute { restore() }

    /** Ask the service something harmless that still needs the key. */
    fun test() = exec.execute {
        if (!configured()) { lastError = "not configured"; return@execute }
        lastAttemptAt = System.currentTimeMillis()
        try {
            val (code, _) = request("GET", "/api/walks?since=${System.currentTimeMillis()}", null)
            if (code == 200) ok("test: connected") else fail("test: HTTP $code")
        } catch (e: IOException) {
            fail("test: ${describe(e)}")
        }
    }

    /** For Settings → Sync. The key itself never leaves this class. */
    fun status(): String = JSONObject()
        .put("url", url())
        .put("keySet", key().isNotEmpty())
        .put("configured", configured())
        .put("queued", queued)
        .put("lastOkAt", lastOkAt)
        .put("lastAttemptAt", lastAttemptAt)
        .put("lastError", lastError)
        .put("lastRestored", lastRestored)
        .toString()

    // ---- background thread only ----------------------------------------------

    private fun flush(force: Boolean = false) {
        if (!configured()) return
        var queue = readQueue()
        queued = queue.length()
        if (queue.length() == 0) { if (force) test(); return }
        while (queue.length() > 0) {
            val n = minOf(queue.length(), BATCH)
            val batch = JSONArray()
            for (i in 0 until n) batch.put(queue.get(i))
            lastAttemptAt = System.currentTimeMillis()
            try {
                val (code, body) = request("POST", "/api/walks", JSONObject().put("walks", batch).toString())
                if (code != 200) { fail("send: HTTP $code ${body.take(120)}"); return }
                val rest = JSONArray()
                for (i in n until queue.length()) rest.put(queue.get(i))
                writeQueue(rest)
                queue = rest
                queued = rest.length()
                ok("sent $n walk(s): $body")
            } catch (e: IOException) {
                fail("send: ${describe(e)}")
                return
            }
        }
    }

    private fun restoreIfEmpty() {
        if (configured() && history.isEmpty()) restore()
    }

    private fun restore() {
        if (!configured()) { lastError = "not configured"; return }
        lastAttemptAt = System.currentTimeMillis()
        try {
            val (code, body) = request("GET", "/api/walks", null)
            if (code != 200) { fail("restore: HTTP $code"); return }
            val arr = JSONObject(body).optJSONArray("walks") ?: JSONArray()
            val walks = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(History.Walk::from) }
            lastRestored = history.merge(walks)
            ok("restore: ${walks.size} on the service, $lastRestored new here")
        } catch (e: Exception) {
            fail("restore: ${describe(e)}")
        }
    }

    /** Once per service address: queue every walk already on the console. */
    private fun backfillIfNeeded() {
        if (!configured()) return
        val flag = "backfilled:" + url()
        if (prefs.getBoolean(flag, false)) return
        val all = history.all()
        if (all.isNotEmpty()) appendToQueue(all.map { it.json() })
        prefs.edit().putBoolean(flag, true).apply()
        Log.i(TAG, "sync: queued ${all.size} existing walk(s) for ${url()}")
    }

    private fun request(method: String, path: String, body: String?): Pair<Int, String> {
        val c = URL(url() + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("Authorization", "Bearer " + key())
            c.setRequestProperty("X-Stride-Device", DEVICE)
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally {
            c.disconnect()
        }
    }

    private fun ok(what: String) {
        lastOkAt = System.currentTimeMillis()
        lastError = ""
        Log.i(TAG, "sync: $what")
    }

    private fun fail(what: String) {
        lastError = what
        Log.w(TAG, "sync: $what")
    }

    /** SSL failures say which: the Android 7 trust store is the likely one. */
    private fun describe(e: Exception): String =
        "${e.javaClass.simpleName}: ${e.message ?: ""}".take(160)

    private fun readQueue(): JSONArray = try {
        if (queueFile.exists()) JSONArray(queueFile.readText().ifBlank { "[]" }) else JSONArray()
    } catch (e: Exception) {
        Log.w(TAG, "sync: queue unreadable (${e.message}) — starting empty")
        JSONArray()
    }

    private fun writeQueue(arr: JSONArray) {
        val tmp = File(queueFile.parentFile, "sync_queue.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(queueFile)) { queueFile.writeText(arr.toString()); tmp.delete() }
    }

    private fun appendToQueue(items: List<JSONObject>) {
        val q = readQueue()
        items.forEach { q.put(it) }
        writeQueue(q)
        queued = q.length()
    }

    companion object {
        private const val TAG = "Stride"
        private const val PREFS = "stride_sync"
        private const val KEY_URL = "url"
        private const val KEY_KEY = "key"
        /** Names this console to the service; see X-Stride-Device there. */
        const val DEVICE = "treadmill"
        private const val BATCH = 500
        private const val RETRY_MIN = 5L
    }
}
