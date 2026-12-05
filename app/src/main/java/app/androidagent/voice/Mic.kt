package app.androidagent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Records 16 kHz mono audio and finds where speech starts and ends with a simple energy detector, so the user
 * doesn't have to tap to stop. Callbacks arrive on the main thread.
 *
 * In barge-in mode it listens while the assistant is talking (with echo cancellation) and reports speech only
 * when it's clearly louder than the assistant's own voice coming back through the speaker.
 */
class Mic(private val listener: Listener, private val bargeIn: Boolean = false) {

    interface Listener {
        fun onLevel(db: Float) {}
        fun onSpeechStart() {}
        /** The utterance, as 16 kHz float samples. */
        fun onUtterance(samples: FloatArray)
        fun onNoSpeech()
        fun onMicError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    @Volatile private var finishNow = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission") // Callers check RECORD_AUDIO first.
    fun start() {
        if (running) return
        running = true
        finishNow = false
        thread = Thread({ loop() }, "mic").apply { start() }
    }

    /** Ends the utterance now and delivers what was heard so far. */
    fun finish() { finishNow = true }

    /** Stops without delivering anything. */
    fun cancel() {
        running = false
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val rate = 16_000
        val frame = rate / 50 // 20 ms
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = if (bargeIn) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val rec = try {
            AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, frame * 8))
        } catch (e: Exception) {
            post { listener.onMicError("Couldn't open the microphone.") }
            running = false
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            post { listener.onMicError("Couldn't open the microphone.") }
            running = false
            return
        }
        val aec = if (bargeIn && AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
        val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } else null

        val buf = ShortArray(frame)
        val audio = ShortArrayBuilder()
        val preRoll = ArrayDeque<ShortArray>() // keep the 300 ms before speech starts, so first syllables aren't cut
        var floor = -60f
        var speechFrames = 0
        var silenceFrames = 0
        var inSpeech = false
        var frames = 0
        val margin = if (bargeIn) 18f else 10f
        val startFrames = if (bargeIn) 12 else 3   // 240 ms of clear speech to interrupt, 60 ms otherwise
        val endFrames = 45                         // 900 ms of silence ends the utterance
        val noSpeechFrames = if (bargeIn) Int.MAX_VALUE else 350 // 7 s
        val maxFrames = 1000                       // 20 s
        val ignoreFrames = if (bargeIn) 20 else 5  // let echo or the start beep settle

        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, frame)
                if (n < 0) {
                    // The mic was taken away (a call started, or another app grabbed it).
                    running = false
                    post { listener.onMicError("The microphone stopped.") }
                    break
                }
                if (n == 0) continue
                frames++
                var sum = 0.0
                for (i in 0 until n) sum += buf[i] * buf[i].toDouble()
                val rms = sqrt(sum / n)
                val db = (20 * log10(max(rms, 1.0) / 32768.0)).toFloat()
                if (frames % 3 == 0) post { listener.onLevel(db) }

                if (!inSpeech) {
                    preRoll.addLast(buf.copyOf(n))
                    if (preRoll.size > 15) preRoll.removeFirst()
                    if (frames > ignoreFrames) {
                        // Track the background level slowly, so a steady fan or the assistant's echo becomes the baseline.
                        floor = if (db < floor) floor * 0.9f + db * 0.1f else floor * 0.995f + db * 0.005f
                    } else floor = max(floor, db)
                    val loud = frames > ignoreFrames && db > floor + margin && db > -50f
                    speechFrames = if (loud) speechFrames + 1 else 0
                    if (speechFrames >= startFrames) {
                        inSpeech = true
                        preRoll.forEach { audio.add(it) }
                        preRoll.clear()
                        post { listener.onSpeechStart() }
                    } else if (frames >= noSpeechFrames) {
                        running = false
                        post { listener.onNoSpeech() }
                        break
                    }
                } else {
                    audio.add(buf, n)
                    silenceFrames = if (db < floor + margin / 2) silenceFrames + 1 else 0
                    if (silenceFrames >= endFrames || audio.size >= maxFrames * frame || finishNow) break
                }
                if (finishNow && !inSpeech) {
                    running = false
                    post { listener.onNoSpeech() }
                    break
                }
            }
        } finally {
            runCatching { rec.stop() }
            rec.release()
            aec?.release()
            ns?.release()
        }
        if (running && inSpeech) {
            running = false
            val samples = audio.toFloats()
            post { listener.onUtterance(samples) }
        }
    }

    private fun post(block: () -> Unit) { main.post(block) }

    private class ShortArrayBuilder {
        private var data = ShortArray(16_000 * 4)
        var size = 0
            private set

        fun add(src: ShortArray, n: Int = src.size) {
            if (size + n > data.size) data = data.copyOf(max(data.size * 2, size + n))
            System.arraycopy(src, 0, data, size, n)
            size += n
        }

        fun toFloats() = FloatArray(size) { data[it] / 32768f }
    }
}
