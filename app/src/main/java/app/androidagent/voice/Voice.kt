package app.androidagent.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Speech in and out, on the phone. Speech to text uses the bundled Whisper model when the user has downloaded it
 * and turned it on, otherwise Android's on-device recognizer, otherwise the phone's default recognition service.
 * Must be used from the main thread.
 */
class Voice(private val context: Context) {

    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onListenError(message: String)
        fun onLevel(rms: Float) {}
        /** Whisper only: speech ended and is being turned into text. */
        fun onTranscribing() {}
    }

    private var recognizer: SpeechRecognizer? = null
    private var triedOnDevice = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    var listening = false
        private set
    var speaking = false
        private set

    /** Use the downloaded Whisper model for speech to text. */
    var useWhisper = false
    /** While speaking, listen for the user talking over the reply and stop to hear them (needs echo cancellation). */
    var interruptByVoice = false

    private val main = Handler(Looper.getMainLooper())
    /** Bumped on every listen/stop, so a transcript that finishes after the user cancelled is dropped. */
    private var listenSession = 0
    private var utterance = 0
    private var mic: Mic? = null
    private var monitor: Mic? = null

    val usingOnDevice: Boolean get() = triedOnDevice
    /** Talking over a reply needs echo cancellation, or the reply's own sound would interrupt it. */
    val canInterruptByVoice: Boolean get() = android.media.audiofx.AcousticEchoCanceler.isAvailable()
    val usingWhisper: Boolean get() = useWhisper && WhisperEngine.supported && WhisperEngine.isDownloaded(context)

    init {
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) tts?.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        }
    }

    fun listen(listener: Listener, preferOnDevice: Boolean = true) {
        stopListening()
        if (usingWhisper) {
            listenWhisper(listener, null)
            return
        }
        val onDevice = preferOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        triedOnDevice = onDevice
        val r = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else systemRecognizer()?.let { SpeechRecognizer.createSpeechRecognizer(context, it) }
            ?: SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { listening = true }
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = listener.onLevel(rmsdB)
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit

            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let(listener::onPartial)
            }

            override fun onResults(results: Bundle?) {
                listening = false
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isBlank()) listener.onListenError("I didn't catch that.") else listener.onFinal(text)
            }

            override fun onError(error: Int) {
                listening = false
                val modelMissing = error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    error == SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS
                if (onDevice && modelMissing) {
                    listen(listener, preferOnDevice = false)
                    return
                }
                listener.onListenError(when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't catch that."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed."
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition needs a connection."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recognizer is busy. Try again."
                    else -> "Speech recognition error $error."
                })
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        r.startListening(intent)
    }

    /** Records with [Mic] and transcribes with Whisper. [startedMic] continues a recording that's already running. */
    private fun listenWhisper(listener: Listener, startedMic: Mic?) {
        listening = true
        val m = startedMic ?: Mic(object : Mic.Listener {
            override fun onLevel(db: Float) = listener.onLevel(db)
            override fun onSpeechStart() = listener.onPartial("…")
            override fun onUtterance(samples: FloatArray) = transcribe(samples, listener)
            override fun onNoSpeech() { listening = false; mic = null; listener.onListenError("I didn't catch that.") }
            override fun onMicError(message: String) { listening = false; mic = null; listener.onListenError(message) }
        })
        mic = m
        if (startedMic == null) m.start()
    }

    private fun transcribe(samples: FloatArray, listener: Listener) {
        mic = null
        val session = listenSession
        listener.onTranscribing()
        Thread {
            val text = try { WhisperEngine.transcribe(context, samples) } catch (_: Throwable) { null }
            main.post {
                if (session != listenSession) return@post
                listening = false
                when {
                    text == null -> listener.onListenError("The speech model couldn't run. Turn it off in Settings.")
                    text.isBlank() -> listener.onListenError("I didn't catch that.")
                    else -> listener.onFinal(text)
                }
            }
        }.start()
    }

    /** Ends the current utterance now (tap while listening) and transcribes what was heard. */
    fun finishListening(): Boolean {
        val m = mic ?: return false
        m.finish()
        return true
    }

    /** The phone's own recognition service, skipping this app's placeholder service. */
    private fun systemRecognizer(): ComponentName? {
        val services = context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { it.serviceInfo }
            .filter { it.packageName != context.packageName }
        val preferred = services.firstOrNull { it.packageName.startsWith("com.google.android") } ?: services.firstOrNull()
        return preferred?.let { ComponentName(it.packageName, it.name) }
    }

    fun stopListening() {
        listening = false
        listenSession++
        mic?.cancel()
        mic = null
        recognizer?.run {
            cancel()
            destroy()
        }
        recognizer = null
    }

    /**
     * Speaks [text]. [onDone] runs when it finishes on its own. With [interruptByVoice] on and an [interrupt]
     * listener given, the user can talk over the reply: speech stops and what they say goes to [interrupt].
     */
    fun speak(text: String, interrupt: Listener? = null, onInterrupted: () -> Unit = {}, onDone: () -> Unit = {}) {
        val t = tts
        if (t == null || !ttsReady) {
            onDone()
            return
        }
        speaking = true
        // Callbacks for an earlier utterance (stopped or flushed) arrive late; only the current one counts.
        val id = "u${++utterance}"
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finished(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId)
            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { if (utteranceId == "u$utterance") { speaking = false; stopMonitor() } }
            }

            private fun finished(utteranceId: String?) {
                main.post {
                    if (utteranceId != "u$utterance" || !speaking) return@post
                    speaking = false
                    stopMonitor()
                    onDone()
                }
            }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (interruptByVoice && interrupt != null && canInterruptByVoice) startMonitor(interrupt, onInterrupted)
    }

    private fun startMonitor(interrupt: Listener, onInterrupted: () -> Unit) {
        stopMonitor()
        lateinit var m: Mic
        m = Mic(object : Mic.Listener {
            override fun onSpeechStart() {
                if (monitor !== m) return
                monitor = null
                speaking = false
                tts?.stop()
                onInterrupted()
                if (usingWhisper) {
                    interrupt.onPartial("…")
                    listenWhisper(interrupt, m) // keep recording: the user's first words are already in this take
                } else {
                    m.cancel()
                    listen(interrupt)
                }
            }
            override fun onLevel(db: Float) { if (mic === m) interrupt.onLevel(db) }
            override fun onUtterance(samples: FloatArray) { if (mic === m) transcribe(samples, interrupt) }
            override fun onNoSpeech() = Unit
            override fun onMicError(message: String) { if (mic === m) { listening = false; mic = null; interrupt.onListenError(message) } }
        }, bargeIn = true)
        monitor = m
        m.start()
    }

    private fun stopMonitor() {
        monitor?.cancel()
        monitor = null
    }

    fun stopSpeaking() {
        speaking = false
        stopMonitor()
        tts?.stop()
    }

    fun shutdown() {
        stopListening()
        stopMonitor()
        tts?.shutdown()
        tts = null
    }
}
