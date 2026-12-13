package com.yahea.bot.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

enum class VoicePhase {
    IDLE,
    LISTENING,
    PROCESSING,
    SPEAKING
}

data class VoiceUiState(
    val phase: VoicePhase = VoicePhase.IDLE,
    val handsFreeCallActive: Boolean = false,
    val partialTranscript: String = "",
    val rmsLevel: Float = 0f,
    val errorHint: String? = null
)

class VoiceManager(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val _uiState = MutableStateFlow(VoiceUiState())
    val uiState = _uiState.asStateFlow()

    private var onFinalTranscriptCallback: ((String) -> Unit)? = null
    private var pendingSpeakAfterInit: Pair<String, (() -> Unit)?>? = null
    private var activeUtteranceCallback: (() -> Unit)? = null

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val arabicLocale = Locale("ar")
                val res = tts?.setLanguage(arabicLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.getDefault()
                }
                tts?.setSpeechRate(1.04f)
                ttsReady = true

                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _uiState.value = _uiState.value.copy(phase = VoicePhase.SPEAKING)
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            val cb = activeUtteranceCallback
                            activeUtteranceCallback = null
                            if (_uiState.value.handsFreeCallActive) {
                                cb?.invoke()
                            } else {
                                _uiState.value = _uiState.value.copy(phase = VoicePhase.IDLE)
                                cb?.invoke()
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            val cb = activeUtteranceCallback
                            activeUtteranceCallback = null
                            _uiState.value = _uiState.value.copy(phase = VoicePhase.IDLE)
                            cb?.invoke()
                        }
                    }
                })

                pendingSpeakAfterInit?.let { (text, cb) ->
                    pendingSpeakAfterInit = null
                    speak(text, cb)
                }
            }
        }
    }

    fun startSingleListening(onTranscript: (String) -> Unit) {
        _uiState.value = _uiState.value.copy(handsFreeCallActive = false, errorHint = null)
        onFinalTranscriptCallback = onTranscript
        startListeningInternal()
    }

    fun startHandsFreeCall(onTranscript: (String) -> Unit) {
        _uiState.value = _uiState.value.copy(handsFreeCallActive = true, errorHint = null)
        onFinalTranscriptCallback = onTranscript
        startListeningInternal()
    }

    fun resumeHandsFreeListeningIfActive() {
        if (_uiState.value.handsFreeCallActive) {
            mainHandler.postDelayed({
                if (_uiState.value.handsFreeCallActive && _uiState.value.phase != VoicePhase.SPEAKING) {
                    startListeningInternal()
                }
            }, 250L)
        }
    }

    fun stopAllVoice() {
        mainHandler.post {
            _uiState.value = VoiceUiState(phase = VoicePhase.IDLE, handsFreeCallActive = false)
            activeUtteranceCallback = null
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
        }
    }

    fun stopSpeakingOnly() {
        mainHandler.post {
            activeUtteranceCallback = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
            if (!_uiState.value.handsFreeCallActive) {
                _uiState.value = _uiState.value.copy(phase = VoicePhase.IDLE)
            }
        }
    }

    fun markProcessing() {
        _uiState.value = _uiState.value.copy(phase = VoicePhase.PROCESSING, partialTranscript = "")
    }

    fun markIdleIfNotInCall() {
        if (!_uiState.value.handsFreeCallActive) {
            _uiState.value = _uiState.value.copy(phase = VoicePhase.IDLE)
        }
    }

    fun speak(rawText: String, onFinished: (() -> Unit)? = null) {
        val cleanText = rawText
            .replace(Regex("[*_`#>]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(3500)

        if (cleanText.isEmpty()) {
            onFinished?.invoke()
            return
        }

        mainHandler.post {
            if (!ttsReady || tts == null) {
                pendingSpeakAfterInit = cleanText to onFinished
                return@post
            }

            // اختر العربية إذا احتوى النص على حروف عربية، وإلا الإنجليزية
            val hasArabic = cleanText.any { it in '\u0600'..'\u06FF' }
            val targetLocale = if (hasArabic) Locale("ar") else Locale.US
            val langResult = tts?.setLanguage(targetLocale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale.getDefault()
            }

            activeUtteranceCallback = onFinished
            _uiState.value = _uiState.value.copy(phase = VoicePhase.SPEAKING)
            val id = UUID.randomUUID().toString()
            tts?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, id)
        }
    }

    private fun startListeningInternal() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _uiState.value = _uiState.value.copy(
                    phase = VoicePhase.IDLE,
                    handsFreeCallActive = false,
                    errorHint = "خدمة التعرف الصوتي غير متوفرة على النظام."
                )
                return@post
            }

            try {
                tts?.stop()
                speechRecognizer?.destroy()
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            _uiState.value = _uiState.value.copy(
                                phase = VoicePhase.LISTENING,
                                partialTranscript = "",
                                errorHint = null
                            )
                        }

                        override fun onBeginningOfSpeech() {}

                        override fun onRmsChanged(rmsdB: Float) {
                            _uiState.value = _uiState.value.copy(
                                rmsLevel = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                            )
                        }

                        override fun onBufferReceived(buffer: ByteArray?) {}

                        override fun onEndOfSpeech() {
                            _uiState.value = _uiState.value.copy(rmsLevel = 0f)
                        }

                        override fun onError(error: Int) {
                            val fatalPermission = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                            val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT

                            if (!fatalPermission && recoverable && _uiState.value.handsFreeCallActive) {
                                mainHandler.postDelayed({
                                    if (_uiState.value.handsFreeCallActive) {
                                        startListeningInternal()
                                    }
                                }, 450L)
                            } else {
                                _uiState.value = _uiState.value.copy(
                                    phase = VoicePhase.IDLE,
                                    handsFreeCallActive = if (fatalPermission) false else _uiState.value.handsFreeCallActive,
                                    errorHint = if (fatalPermission) "يرجى منح إذن الميكروفون للتحدث المباشر." else null
                                )
                            }
                        }

                        override fun onResults(results: Bundle?) {
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val spoken = matches?.firstOrNull()?.trim().orEmpty()
                            if (spoken.isNotEmpty()) {
                                _uiState.value = _uiState.value.copy(
                                    phase = VoicePhase.PROCESSING,
                                    partialTranscript = spoken,
                                    rmsLevel = 0f
                                )
                                onFinalTranscriptCallback?.invoke(spoken)
                            } else if (_uiState.value.handsFreeCallActive) {
                                startListeningInternal()
                            } else {
                                _uiState.value = _uiState.value.copy(phase = VoicePhase.IDLE, rmsLevel = 0f)
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            val partial = matches?.firstOrNull().orEmpty()
                            if (partial.isNotBlank()) {
                                _uiState.value = _uiState.value.copy(partialTranscript = partial)
                            }
                        }

                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-SA")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    phase = VoicePhase.IDLE,
                    handsFreeCallActive = false,
                    errorHint = e.message
                )
            }
        }
    }

    fun release() {
        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = null
                tts?.shutdown()
                tts = null
            } catch (_: Exception) {
            }
        }
    }
}
