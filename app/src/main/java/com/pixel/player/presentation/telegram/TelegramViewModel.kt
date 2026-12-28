package com.pixel.player.presentation.telegram

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pixel.player.data.model.AudioOutputMode
import com.pixel.player.data.model.Song
import com.pixel.player.data.preferences.UserPreferencesRepository
import com.pixel.player.data.service.player.HiFiCapabilityChecker
import com.pixel.player.data.telegram.TelegramManager
import dagger.hilt.android.qualifiers.ApplicationContext
import com.pixel.player.data.telegram.TelegramTrack
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bridges [TelegramManager] to the screen. Finished downloads are turned
 * into a [Song] pointing at the local file and emitted on [playRequests];
 * the screen hands them to the existing PlayerViewModel, so playback,
 * notification and MediaSession stay PixelPlayer's own.
 */
@HiltViewModel
class TelegramViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: TelegramManager,
    private val userPreferencesRepository: UserPreferencesRepository,
) : ViewModel() {

    val authState = manager.authState
    val results = manager.results
    val searching = manager.searching
    val searchStatus = manager.searchStatus
    val error = manager.error
    val download = manager.download
    val playbackStatus = manager.playbackStatus

    /** Existing output-mode preference the engine actually reads. */
    val audioOutputMode = userPreferencesRepository.audioOutputModeFlow

    /**
     * True only where Android 14+ preferred-mixer bit-perfect can engage.
     * On Android 12 the toggle still records the preference, but the engine
     * falls back to the standard mixer path (may not bypass Dolby) until the
     * direct UAC driver port lands.
     */
    val bitPerfectUsbSupported: Boolean =
        AudioOutputMode.isBitPerfectUsbAvailable(
            pcmFloatSupported = HiFiCapabilityChecker.isSupported()
        )
    val androidVersion: Int = Build.VERSION.SDK_INT

    fun setBitPerfectUsb(enabled: Boolean) {
        viewModelScope.launch {
            userPreferencesRepository.setAudioOutputMode(
                if (enabled) AudioOutputMode.BIT_PERFECT_USB else AudioOutputMode.SYSTEM_DEFAULT
            )
            manager.setPlaybackStatus(
                if (enabled) {
                    if (bitPerfectUsbSupported) {
                        "Bit-perfect USB DAC on — applies when a USB DAC offers a bit-perfect mixer"
                    } else {
                        "Bit-perfect USB DAC on (preference saved). Android $androidVersion " +
                            "has no bit-perfect mixer, so output still uses the Android mixer " +
                            "and may not bypass Dolby until the direct UAC driver arrives."
                    }
                } else {
                    "Bit-perfect USB DAC off — standard Android output"
                }
            )
        }
    }

    private val _playRequests = MutableSharedFlow<Song>(extraBufferCapacity = 4)
    val playRequests: SharedFlow<Song> = _playRequests.asSharedFlow()

    init {
        manager.ensureStarted()
        viewModelScope.launch {
            manager.completedDownloads.collect { completed ->
                val song = withContext(Dispatchers.IO) {
                    runCatching { toSong(completed.track, completed.path) }
                        .onFailure { e ->
                            manager.reportError(
                                "Could not prepare ${completed.track.title} for playback: ${e.message}"
                            )
                        }
                        .getOrNull()
                }
                if (song != null) {
                    manager.setPlaybackStatus("Starting playback: ${song.title}")
                    _playRequests.emit(song)
                }
            }
        }
    }

    fun saveApiKeys(apiId: String, apiHash: String) = manager.saveApiKeys(apiId, apiHash)
    fun submitPhoneNumber(phone: String) = manager.submitPhoneNumber(phone)
    fun submitCode(code: String) = manager.submitCode(code)
    fun submitPassword(password: String) = manager.submitPassword(password)
    fun logOut() = manager.logOut()
    fun clearError() = manager.clearError()
    fun search(query: String) = manager.search(query)
    fun loadMore() = manager.loadMore()
    fun play(track: TelegramTrack) = manager.downloadForPlayback(track)

    private fun toSong(track: TelegramTrack, path: String): Song {
        val source = File(path)
        require(source.isFile && source.length() > 0L) {
            "downloaded file missing or empty"
        }
        // TDLib's local path often has no audio extension, and document
        // messages carry mime application/octet-stream. Either can make
        // ExoPlayer pick no extractor and fail silently. Play a copy named
        // with the real extension and a mapped audio mime type instead.
        val file = copyForPlayback(track, source)
        var durationMs = track.durationSec * 1000L
        var bitrate: Int? = track.bitrateKbps?.toInt()?.times(1000)
        var sampleRate: Int? = null
        try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(path)
            if (durationMs <= 0) {
                durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            }
            bitrate = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toIntOrNull() ?: bitrate
            sampleRate = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)
                ?.toIntOrNull()
            retriever.release()
        } catch (_: Exception) {
            // Telegram metadata above is enough to play.
        }
        return Song(
            id = "telegram:${track.chatId}:${track.messageId}",
            title = track.title,
            artist = track.performer.ifBlank { track.chatTitle.ifBlank { "Telegram" } },
            artistId = -1L,
            album = track.chatTitle.ifBlank { "Telegram" },
            albumId = -1L,
            path = file.path,
            contentUriString = Uri.fromFile(file).toString(),
            albumArtUriString = null,
            duration = durationMs,
            mimeType = playbackMimeType(track, file),
            bitrate = bitrate,
            sampleRate = sampleRate,
        )
    }

    private fun copyForPlayback(track: TelegramTrack, source: File): File {
        val ext = track.fileName.substringAfterLast('.', "")
            .lowercase()
            .takeIf { it.isNotBlank() && it.length <= 5 }
            ?: when (track.format.uppercase()) {
                "FLAC" -> "flac"
                "WAV", "WAVE" -> "wav"
                "AIFF", "AIF" -> "aiff"
                "ALAC", "M4A", "DOLBY ATMOS (E-AC3)" -> "m4a"
                "MKA" -> "mka"
                else -> "flac"
            }
        val dir = File(context.filesDir, "telegram-play").apply { mkdirs() }
        val safeBase = track.fileName.substringBeforeLast('.', track.title)
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .take(80)
            .ifBlank { "telegram-song" }
        val target = File(dir, "$safeBase.$ext")
        if (target.absolutePath != source.absolutePath) {
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
        // Keep only the current song copy; storage must not accumulate.
        dir.listFiles()?.forEach { other ->
            if (other.absolutePath != target.absolutePath) other.delete()
        }
        return target
    }

    private fun playbackMimeType(track: TelegramTrack, file: File): String? {
        val ext = file.extension.lowercase()
        return when (ext) {
            "flac" -> "audio/flac"
            "wav", "wave" -> "audio/x-wav"
            "aiff", "aif" -> "audio/x-aiff"
            "m4a", "alac" -> "audio/mp4"
            "mka" -> "audio/x-matroska"
            else -> track.mimeType
                .takeIf { it.startsWith("audio/") && it != "application/octet-stream" }
        }
    }
}
