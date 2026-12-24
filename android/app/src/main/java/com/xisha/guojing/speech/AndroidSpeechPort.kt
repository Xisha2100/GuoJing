package com.xisha.guojing.speech

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice

class AndroidSpeechPort(context: Context) : SpeechPort {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private val playback = SpeechPlayback(
        enqueue = { text, id, flush ->
            val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            runCatching { engine?.speak(text, mode, null, id) == TextToSpeech.SUCCESS }.getOrDefault(false)
        },
        halt = { runCatching { engine?.stop() } },
    )

    init {
        engine = try {
            TextToSpeech(context.applicationContext) { status ->
                main.post {
                    val tts = engine ?: return@post
                    val ready = status == TextToSpeech.SUCCESS &&
                        runCatching { configure(tts) }.getOrDefault(false)
                    playback.initialized(ready)
                }
            }
        } catch (_: RuntimeException) {
            playback.initialized(false)
            null
        }
    }

    private fun configure(tts: TextToSpeech): Boolean {
        // setLanguage can silently pick an online voice. Only request explicitly installed voices.
        val candidates = tts.voices.orEmpty().mapNotNull { voice ->
            val features = voice.features.orEmpty()
            @Suppress("DEPRECATION")
            val network = voice.isNetworkConnectionRequired ||
                TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS in features
            val installed = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features
            val rank = offlineChineseRank(voice.locale, network, installed) ?: return@mapNotNull null
            voice to rank
        }.sortedWith(
            compareByDescending<Pair<Voice, Int>> { it.second }
                .thenByDescending { it.first.quality }.thenBy { it.first.name },
        )
        val selected = candidates.firstOrNull { (voice, _) ->
            tts.setVoice(voice) == TextToSpeech.SUCCESS
        } ?: return false
        if (tts.voice?.name != selected.first.name) return false
        val audio = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        if (tts.setAudioAttributes(audio) != TextToSpeech.SUCCESS) return false
        return tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { main.post { playback.range(id) } }
            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) {
                main.post { playback.range(id, start, end) }
            }
            override fun onDone(id: String) { main.post { playback.finished(id) } }
            override fun onStop(id: String, interrupted: Boolean) { main.post { playback.interrupted(id) } }
            @Deprecated("Legacy callback")
            override fun onError(id: String) { main.post { playback.failed(id) } }
            override fun onError(id: String, errorCode: Int) { main.post { playback.failed(id) } }
        }) == TextToSpeech.SUCCESS
    }

    override val state = playback.state
    override fun setRangeListener(listener: (Int, Int) -> Unit) = playback.setRangeListener(listener)
    override fun speak(text: String) = playback.speak(text)
    override fun stop() = playback.stop()

    override fun close() {
        playback.close()
        val tts = engine
        engine = null
        runCatching { tts?.shutdown() }
    }
}
