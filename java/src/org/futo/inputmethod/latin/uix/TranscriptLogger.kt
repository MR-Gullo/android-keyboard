package org.futo.inputmethod.latin.uix

import android.content.Context
import android.os.Build
import android.os.Environment
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.*

/**
 * Data class representing a single voice transcript entry.
 * Matches the format used by Spokenly/Wispr Flow for compatibility
 * with existing archive workflows.
 */
@Serializable
data class TranscriptEntry(
    val transcriptId: String,
    val asrText: String,
    val formattedText: String,
    val timestamp: String,
    val language: String? = null,
    val duration: Float? = null,
    val app: String? = null,
    val audioFile: String? = null
)

/**
 * Utility for logging voice dictation transcripts and audio to local storage.
 *
 * Archives are stored in date-organized folders for easy retrieval via adb/MTP.
 * Each transcript creates a paired JSON metadata file and WAV audio file.
 *
 * Storage location: /sdcard/Android/data/org.futo.inputmethod.latin/files/FutoVoiceArchive/
 */
object TranscriptLogger {
    private const val ARCHIVE_DIR_NAME = "FutoVoiceArchive"
    private val json = Json { prettyPrint = true }
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)

    /**
     * Get the archive directory, creating it if necessary.
     * Uses external storage for adb/MTP access.
     */
    fun getArchiveDir(context: Context): File? {
        val baseDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+: use app-specific external dir
            context.getExternalFilesDir(null)
        } else {
            // Older: use public external storage
            @Suppress("DEPRECATION")
            Environment.getExternalStorageDirectory()
        }

        if (baseDir == null) return null

        val archiveDir = File(baseDir, ARCHIVE_DIR_NAME)
        if (!archiveDir.exists()) {
            archiveDir.mkdirs()
        }
        return archiveDir
    }

    /**
     * Get today's date-organized subdirectory
     */
    private fun getTodayDir(context: Context): File? {
        val archiveDir = getArchiveDir(context) ?: return null
        val today = dateFormat.format(Date())
        val todayDir = File(archiveDir, today)
        if (!todayDir.exists()) {
            todayDir.mkdirs()
        }
        return todayDir
    }

    /**
     * Log a transcript entry AND audio to disk.
     *
     * @param context Android context for file access
     * @param rawText Original ASR output before sanitization
     * @param sanitizedText Cleaned/formatted transcript text
     * @param audioSamples Raw PCM float samples from AudioRecognizer (optional)
     * @param sampleRate Audio sample rate, typically 16000 for Whisper
     * @param language Detected language code (e.g., "en", "es")
     * @param duration Recording duration in seconds
     */
    fun log(
        context: Context,
        rawText: String,
        sanitizedText: String,
        audioSamples: FloatArray? = null,
        sampleRate: Int = 16000,
        language: String? = null,
        duration: Float? = null
    ) {
        val todayDir = getTodayDir(context) ?: return
        val transcriptId = UUID.randomUUID().toString()

        // Save audio as WAV if available
        val audioFileName = if (audioSamples != null && audioSamples.isNotEmpty()) {
            val wavFile = File(todayDir, "$transcriptId.wav")
            try {
                saveWav(wavFile, audioSamples, sampleRate)
                "$transcriptId.wav"
            } catch (e: Exception) {
                null
            }
        } else null

        // Save transcript JSON
        val entry = TranscriptEntry(
            transcriptId = transcriptId,
            asrText = rawText,
            formattedText = sanitizedText,
            timestamp = timestampFormat.format(Date()),
            language = language,
            duration = duration,
            app = null, // Could be enhanced to detect foreground app
            audioFile = audioFileName
        )

        try {
            val jsonFile = File(todayDir, "$transcriptId.json")
            jsonFile.writeText(json.encodeToString(entry))
        } catch (e: Exception) {
            // Silently fail - logging should not interrupt dictation
        }
    }

    /**
     * Convert float samples to WAV file.
     * Audio is mono 16kHz (Whisper format) by default.
     */
    private fun saveWav(file: File, samples: FloatArray, sampleRate: Int) {
        val bitsPerSample = 16
        val channels = 1
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = samples.size * 2  // 16-bit = 2 bytes per sample

        file.outputStream().use { out ->
            // WAV header (44 bytes)
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.writeLittleEndianInt(36 + dataSize)  // file size - 8
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII))
            out.writeLittleEndianInt(16)  // fmt chunk size
            out.writeLittleEndianShort(1)  // PCM format
            out.writeLittleEndianShort(channels)
            out.writeLittleEndianInt(sampleRate)
            out.writeLittleEndianInt(byteRate)
            out.writeLittleEndianShort(blockAlign)
            out.writeLittleEndianShort(bitsPerSample)
            out.write("data".toByteArray(Charsets.US_ASCII))
            out.writeLittleEndianInt(dataSize)

            // Audio data - convert float [-1,1] to 16-bit PCM
            for (sample in samples) {
                val pcm = (sample.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                out.writeLittleEndianShort(pcm.toInt())
            }
        }
    }

    private fun OutputStream.writeLittleEndianInt(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
        write((value shr 16) and 0xFF)
        write((value shr 24) and 0xFF)
    }

    private fun OutputStream.writeLittleEndianShort(value: Int) {
        write(value and 0xFF)
        write((value shr 8) and 0xFF)
    }

    /**
     * Clear all archived transcripts and audio files.
     */
    fun clearArchive(context: Context) {
        getArchiveDir(context)?.deleteRecursively()
    }

    /**
     * Get count of archived transcript entries.
     */
    fun getArchiveCount(context: Context): Int {
        return getArchiveDir(context)?.walkTopDown()
            ?.filter { it.extension == "json" }
            ?.count() ?: 0
    }

    /**
     * Get total size of archive in bytes.
     */
    fun getArchiveSizeBytes(context: Context): Long {
        return getArchiveDir(context)?.walkTopDown()
            ?.filter { it.isFile }
            ?.sumOf { it.length() } ?: 0L
    }
}
