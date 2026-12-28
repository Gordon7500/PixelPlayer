package com.pixel.player.presentation.telegram

import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pixel.player.data.model.Song
import com.pixel.player.data.telegram.TelegramManager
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
    private val manager: TelegramManager,
) : ViewModel() {

    val authState = manager.authState
    val results = manager.results
    val searching = manager.searching
    val searchStatus = manager.searchStatus
    val error = manager.error
    val download = manager.download

    private val _playRequests = MutableSharedFlow<Song>(extraBufferCapacity = 4)
    val playRequests: SharedFlow<Song> = _playRequests.asSharedFlow()

    init {
        manager.ensureStarted()
        viewModelScope.launch {
            manager.completedDownloads.collect { completed ->
                val song = withContext(Dispatchers.IO) {
                    toSong(completed.track, completed.path)
                }
                _playRequests.emit(song)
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
        val file = File(path)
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
            mimeType = track.mimeType.ifBlank { null },
            bitrate = bitrate,
            sampleRate = sampleRate,
        )
    }
}
