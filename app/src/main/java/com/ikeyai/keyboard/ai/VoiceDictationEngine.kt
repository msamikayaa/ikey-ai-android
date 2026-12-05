package com.ikeyai.keyboard.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.ikeyai.keyboard.data.KeyboardPreferences
import com.ikeyai.keyboard.net.Http
import com.ikeyai.keyboard.net.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Records voice to a small M4A (AAC, 16 kHz mono) file and transcribes it with Groq Whisper
 * (`whisper-large-v3-turbo`), or translates it to English (`whisper-large-v3`).
 *
 * Threading: [startRecording], [stopAndDiscard] and the stop part of [stopAndTranscribe] may be
 * called from the main thread; recorder state is guarded by a lock. The upload runs on IO.
 */
class VoiceDictationEngine(
    private val context: Context,
    private val prefs: KeyboardPreferences,
    private val client: OkHttpClient = Http.uploadClient
) {
    private val lock = Any()
    private var recorder: MediaRecorder? = null   // guarded by lock
    private var currentFile: File? = null         // guarded by lock
    private var maxDurationReached = false        // guarded by lock

    @Volatile
    var isRecording: Boolean = false
        private set

    /**
     * Optional: invoked (on the thread that started recording, normally main) when the
     * 2-minute limit stopped the recorder. The caller should then call [stopAndTranscribe].
     */
    @Volatile
    var onMaxDurationReached: (() -> Unit)? = null

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startRecording(): Result<Unit> {
        if (!hasAudioPermission()) {
            return Result.failure(IllegalStateException("Mikrofon izni gerekli. iKey AI uygulamasından mikrofon izni verin."))
        }
        stopAndDiscard()
        synchronized(lock) {
            val file = File(context.cacheDir, "ikey_voice_${System.currentTimeMillis()}.m4a")
            var mr: MediaRecorder? = null
            return try {
                mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }
                mr.setAudioSource(MediaRecorder.AudioSource.MIC)
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioSamplingRate(16000)
                mr.setAudioChannels(1)
                mr.setAudioEncodingBitRate(32000)
                mr.setMaxDuration(MAX_DURATION_MS)
                mr.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        synchronized(lock) { maxDurationReached = true }
                        onMaxDurationReached?.invoke()
                    }
                }
                mr.setOutputFile(file.absolutePath)
                mr.prepare()
                mr.start()

                recorder = mr
                currentFile = file
                maxDurationReached = false
                isRecording = true
                Result.success(Unit)
            } catch (e: Exception) {
                runCatching { mr?.release() }
                file.delete()
                recorder = null
                currentFile = null
                isRecording = false
                Result.failure(IllegalStateException("Mikrofon başlatılamadı. Başka bir uygulama kullanıyor olabilir.", e))
            }
        }
    }

    fun stopAndDiscard() {
        stopRecording()?.delete()
    }

    /**
     * Stops the recorder and returns the finished file (or null if nothing was recording).
     * Cheap; safe on the main thread.
     */
    private fun stopRecording(): File? = synchronized(lock) {
        val mr = recorder
        val file = currentFile
        if (mr != null) {
            if (!maxDurationReached) runCatching { mr.stop() }
            runCatching { mr.release() }
        }
        recorder = null
        currentFile = null
        maxDurationReached = false
        isRecording = false
        file
    }

    /**
     * Stops recording (on the calling thread) and uploads the audio (on IO).
     * [language] = "tr" / "en" hint for transcription; ignored for translation (always English).
     */
    suspend fun stopAndTranscribe(translateToEnglish: Boolean = false, language: String? = null): AiResult {
        val file = stopRecording()
        return transcribe(file, translateToEnglish, language)
    }

    private suspend fun transcribe(file: File?, translateToEnglish: Boolean, language: String?): AiResult =
        withContext(Dispatchers.IO) {
            try {
                if (file == null || !file.exists() || file.length() < MIN_FILE_BYTES) {
                    return@withContext AiResult.Error("Ses kaydı çok kısa veya alınamadı.")
                }
                val apiKey = prefs.groqApiKey
                if (apiKey.isBlank()) {
                    return@withContext AiResult.Error("Sesle yazma için Groq API anahtarı gerekli (ücretsiz).")
                }
                upload(file, apiKey, translateToEnglish, language)
            } finally {
                file?.delete()
            }
        }

    private suspend fun upload(file: File, apiKey: String, translateToEnglish: Boolean, language: String?): AiResult {
        val endpoint = if (translateToEnglish) TRANSLATIONS_ENDPOINT else TRANSCRIPTIONS_ENDPOINT
        val model = if (translateToEnglish) "whisper-large-v3" else "whisper-large-v3-turbo"
        val lang = language?.trim()?.lowercase()?.takeIf { it.length in 2..3 && it.all(Char::isLetter) }

        var serverRetried = false
        for (attemptNo in 0 until 2) {
            val bodyBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("response_format", "json")
                .addFormDataPart("temperature", "0")
            if (!translateToEnglish && lang != null) bodyBuilder.addFormDataPart("language", lang)
            bodyBuilder.addFormDataPart("file", file.name, file.asRequestBody(AUDIO_MEDIA_TYPE))

            val request = Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer $apiKey")
                .header("User-Agent", Http.USER_AGENT)
                .post(bodyBuilder.build())
                .build()

            val (code, respBody, retryAfter) = try {
                client.newCall(request).await().use { response ->
                    Triple(response.code, response.body?.string().orEmpty(), response.header("retry-after"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return AiErrors.fromException(e)
            }

            if (code in 200..299) {
                val text = try {
                    val json = JSONObject(respBody)
                    if (json.isNull("text")) "" else json.optString("text").trim()
                } catch (e: JSONException) {
                    return AiResult.Error(AiErrors.MSG_BAD_RESPONSE)
                }
                return if (text.isBlank()) {
                    AiResult.Error("Konuşma algılanamadı.")
                } else {
                    AiResult.Success(
                        outputText = text,
                        providerUsed = AiProviderType.GROQ,
                        note = if (translateToEnglish) "Ses → İngilizce çevrildi" else "Ses yazıya çevrildi"
                    )
                }
            }
            if (!serverRetried && AiErrors.isRetryableServerError(code)) {
                serverRetried = true
                delay(AiErrors.SERVER_RETRY_DELAY_MS)
                continue
            }
            return AiErrors.fromHttp("Whisper", code, respBody, retryAfter)
        }
        return AiResult.Error(AiErrors.MSG_SERVER_BUSY)
    }

    companion object {
        private const val TRANSCRIPTIONS_ENDPOINT = "https://api.groq.com/openai/v1/audio/transcriptions"
        private const val TRANSLATIONS_ENDPOINT = "https://api.groq.com/openai/v1/audio/translations"
        private val AUDIO_MEDIA_TYPE = "audio/mp4".toMediaType()
        const val MAX_DURATION_MS = 120_000
        private const val MIN_FILE_BYTES = 512L
    }
}
