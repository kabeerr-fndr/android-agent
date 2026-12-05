package app.androidagent.voice

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * On-device speech to text with whisper.cpp. The model (about 60 MB) is downloaded once, on the user's request,
 * checked against a pinned hash, and kept in the app's private storage. Audio never leaves the phone.
 */
object WhisperEngine {
    private const val TAG = "Whisper"
    private const val MODEL_FILE = "ggml-base-q5_1.bin"
    private const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"
    private const val MODEL_SHA256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"
    const val MODEL_MB = 57

    private var handle = 0L
    private val libLoaded: Boolean by lazy {
        try {
            System.loadLibrary("whisper_jni"); true
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "native library unavailable", e); false
        }
    }

    @JvmStatic private external fun nativeInit(path: String): Long
    /** UTF-8 bytes: whisper can produce 4-byte characters that JNI's NewStringUTF can't take. */
    @JvmStatic private external fun nativeTranscribe(handle: Long, samples: FloatArray, language: String, threads: Int): ByteArray
    @JvmStatic private external fun nativeFree(handle: Long)

    fun modelFile(context: Context) = File(context.filesDir, "models/$MODEL_FILE")

    /** True when this phone can run it (64-bit ARM build present). */
    val supported: Boolean get() = libLoaded

    fun isDownloaded(context: Context) = modelFile(context).let { it.exists() && it.length() > 1_000_000 }

    /** Downloads and verifies the model. Blocking; [progress] gets 0-100. Returns null or an error message. */
    fun download(context: Context, progress: (Int) -> Unit): String? {
        val target = modelFile(context)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "$MODEL_FILE.part")
        return try {
            var url = URL(MODEL_URL)
            var conn: HttpURLConnection
            var redirects = 0
            while (true) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                if (code in 300..399 && redirects++ < 5) {
                    url = URL(url, conn.getHeaderField("Location"))
                    conn.disconnect()
                    continue
                }
                if (code != 200) return "Download failed (HTTP $code)."
                break
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: (MODEL_MB * 1_048_576L)
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) { lastPct = pct; progress(pct) }
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash != MODEL_SHA256) {
                tmp.delete()
                return "The downloaded model didn't match its expected checksum, so it was discarded."
            }
            if (!tmp.renameTo(target)) return "Couldn't save the model."
            null
        } catch (e: Exception) {
            tmp.delete()
            "Download failed: ${e.message}"
        }
    }

    /** Frees the model and deletes it, in the background (it may be mid-transcription). */
    fun delete(context: Context) {
        Thread { release(); modelFile(context).delete() }.start()
    }

    /** Frees the model in the background, so the main thread never waits on a running transcription. */
    fun releaseAsync() {
        Thread { release() }.start()
    }

    @Synchronized
    private fun ensureLoaded(context: Context): Boolean {
        if (handle != 0L) return true
        if (!libLoaded || !isDownloaded(context)) return false
        handle = nativeInit(modelFile(context).absolutePath)
        return handle != 0L
    }

    /** Loads the model ahead of the first request, so the first answer isn't slow. */
    fun warmUp(context: Context) {
        Thread { ensureLoaded(context) }.start()
    }

    /** Transcribes 16 kHz mono audio. Blocking. Returns null if the model isn't available. */
    @Synchronized
    fun transcribe(context: Context, samples: FloatArray): String? {
        if (!ensureLoaded(context)) return null
        val lang = Locale.getDefault().language.ifBlank { "en" }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val started = System.currentTimeMillis()
        val text = String(nativeTranscribe(handle, samples, lang, threads), Charsets.UTF_8)
        Log.i(TAG, "transcribed ${samples.size / 16}ms of audio in ${System.currentTimeMillis() - started}ms")
        return cleanup(text)
    }

    @Synchronized
    fun release() {
        if (handle != 0L) nativeFree(handle)
        handle = 0L
    }

    /** Whisper marks silence and noise with bracketed tags like [BLANK_AUDIO] or (music); those aren't speech. */
    private fun cleanup(text: String): String =
        text.replace(Regex("\\[[^\\]]*]|\\([^)]*\\)|\\*[^*]*\\*"), " ").replace(Regex("\\s+"), " ").trim()
}
