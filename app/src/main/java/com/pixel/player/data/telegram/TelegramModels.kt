package com.pixel.player.data.telegram

import androidx.compose.runtime.Immutable

/** Authorization progress of the Telegram (TDLib) source. */
sealed interface TelegramAuthState {
    data object NotStarted : TelegramAuthState
    data object NeedsApiKeys : TelegramAuthState
    data object WaitPhoneNumber : TelegramAuthState
    data class WaitCode(val phoneNumber: String) : TelegramAuthState
    data class WaitPassword(val hint: String) : TelegramAuthState
    data object Ready : TelegramAuthState
    data object LoggingOut : TelegramAuthState
    /** TDLib closed; the single in-process client cannot be recreated safely. */
    data object ClosedNeedsRestart : TelegramAuthState
    data class Waiting(val detail: String) : TelegramAuthState
}

/** One lossless (or Dolby Atmos E-AC3) audio message found by Telegram search. */
@Immutable
data class TelegramTrack(
    val chatId: Long,
    val messageId: Long,
    val fileId: Int,
    val title: String,
    val performer: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val durationSec: Int,
    val date: Int,
    val chatTitle: String,
    /** Display format, e.g. FLAC, ALAC, Dolby Atmos (E-AC3); .m4a is refined by probing. */
    val format: String,
    val needsCodecCheck: Boolean = false,
) {
    val key: String get() = "$chatId:$messageId"

    /**
     * Whether PixelPlayer's ExoPlayer/FFmpeg pipeline can decode this format.
     * DSF/DFF (DSD), APE, WavPack and TTA have no decoder here; showing them
     * as tappable songs that silently fail is dishonest, so they are labelled.
     */
    val isPlayable: Boolean
        get() {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return ext !in UNPLAYABLE_EXT && format.uppercase() !in UNPLAYABLE_FORMATS
        }

    companion object {
        private val UNPLAYABLE_EXT = setOf("dsf", "dff", "ape", "wv", "tta")
        private val UNPLAYABLE_FORMATS = setOf("DSF", "DFF", "APE", "WV", "TTA", "DSD")
    }

    /** Exact average bitrate when size and duration are known, else null. */
    val bitrateKbps: Long?
        get() = if (sizeBytes > 0 && durationSec > 0) sizeBytes * 8 / durationSec / 1000 else null
}

/** In-flight download-then-play progress for one track. */
@Immutable
data class TelegramDownload(
    val trackKey: String,
    val title: String,
    val progress: Float,
    val downloadedBytes: Long,
    val totalBytes: Long,
)

/** A finished download ready to hand to the existing player as a local file. */
data class TelegramCompletedDownload(
    val track: TelegramTrack,
    val path: String,
)
