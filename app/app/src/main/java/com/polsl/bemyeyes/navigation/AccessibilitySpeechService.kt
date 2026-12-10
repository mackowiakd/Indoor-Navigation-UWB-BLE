package com.polsl.bemyeyes.navigation

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class AccessibilitySpeechService(context: Context) : TextToSpeech.OnInitListener {

    enum class Priority { CRITICAL, NAV, INFO }   // CRITICAL = najważniejszy

    var logger: TelemetryLogger? = null

    @Volatile private var engineReady = false
    @Volatile private var currentId: String? = null
    @Volatile private var currentPriority: Priority? = null
    private val priorities = ConcurrentHashMap<String, Priority>()
    private val texts = ConcurrentHashMap<String, String>()
    private val counter = AtomicLong(0)

    private val tts: TextToSpeech = TextToSpeech(context, this)  // na końcu: onInit używa pól wyżej

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val r = tts.setLanguage(Locale("pl", "PL"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.e("TTS_SERVICE", "Brak języka polskiego"); return
        }
        // Głos lokalny (bez sieci) = mniejsze opóźnienie syntezy
        tts.voices?.firstOrNull { it.locale.language == "pl" && !it.isNetworkConnectionRequired }
            ?.let { tts.voice = it }
        tts.setSpeechRate(1.3f)
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {
                currentId = id
                currentPriority = priorities[id]
                log("TTS_START", id)
            }
            override fun onDone(id: String) { log("TTS_DONE", id); finish(id) }
            override fun onStop(id: String, interrupted: Boolean) { log("TTS_STOPPED", id); finish(id) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) { log("TTS_ERROR", id); finish(id) }
        })
        engineReady = true
        announce("Asystent aktywny.", Priority.CRITICAL)
    }

    /**
     * Nowszy komunikat przerywa bieżący o tym samym lub niższym priorytecie.
     * Komunikat o niższym priorytecie niż aktualnie mówiony jest odrzucany (nie czeka w kolejce).
     * pan: -1 = lewe ucho, 0 = środek, 1 = prawe (słuchawki).
     */
    fun announce(text: String, p: Priority, pan: Float = 0f) {
        if (!engineReady) return
        val cur = currentPriority
        if (currentId != null && cur != null && cur.ordinal < p.ordinal) {
            logger?.logEvent("TTS_DROPPED", "${p.name} | $text")
            return
        }
        val id = "${p.name}_${counter.getAndIncrement()}"
        priorities[id] = p
        texts[id] = text
        logger?.logEvent("TTS_REQUEST", "$id | $text")
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_PAN, pan) }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
    }

    // Zgodność wstecz z dotychczasowymi wywołaniami
    fun announceImportant(msg: String)  = announce(msg, Priority.CRITICAL)
    fun announceBackground(msg: String) = announce(msg, Priority.NAV)
    fun announceInfo(msg: String)       = announce(msg, Priority.INFO)   // watchdog

    private fun log(type: String, id: String) {
        logger?.logEvent(type, "$id | ${texts[id] ?: ""}")
    }

    private fun finish(id: String) {
        priorities.remove(id); texts.remove(id)
        if (id == currentId) { currentId = null; currentPriority = null }
    }

    fun terminateService() { tts.stop(); tts.shutdown() }
}