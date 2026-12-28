package com.pixel.player.data.telegram

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.pixel.player.data.preferences.openCredentialPreferences
import com.pixel.player.di.AppScope
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import timber.log.Timber

/**
 * Telegram music source backed by TDLib (community prebuilt
 * `io.github.tdlib-android:core`, same as TG Music; Telegram publishes no
 * official Android TDLib AAR).
 *
 * Exactly one TDLib client exists per process: recreating it after an
 * Activity recreation locks `td.binlog` (TG Music 4.3 lesson). The user's
 * own api_id/api_hash are entered in-app and kept only in the encrypted
 * credential preferences on the phone; nothing is hardcoded.
 *
 * T1 playback is download-then-play through PixelPlayer's existing player.
 * Streaming while downloading, album folders and the D07 direct-USB driver
 * are later phases.
 */
@Singleton
class TelegramManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @AppScope private val appScope: CoroutineScope,
) {
    private val prefs: SharedPreferences =
        openCredentialPreferences(context, PREFS_NAME).prefs

    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.NotStarted)
    val authState: StateFlow<TelegramAuthState> = _authState.asStateFlow()

    private val _results = MutableStateFlow<List<TelegramTrack>>(emptyList())
    val results: StateFlow<List<TelegramTrack>> = _results.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private val _searchStatus = MutableStateFlow("")
    val searchStatus: StateFlow<String> = _searchStatus.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _download = MutableStateFlow<TelegramDownload?>(null)
    val download: StateFlow<TelegramDownload?> = _download.asStateFlow()

    /** Last download/playback transition, shown in the UI so nothing fails silently. */
    private val _playbackStatus = MutableStateFlow<String?>(null)
    val playbackStatus: StateFlow<String?> = _playbackStatus.asStateFlow()

    fun reportError(message: String) {
        _error.value = message
        _playbackStatus.value = message
    }

    fun setPlaybackStatus(message: String?) {
        _playbackStatus.value = message
    }

    private val _completedDownloads = MutableSharedFlow<TelegramCompletedDownload>(extraBufferCapacity = 4)
    val completedDownloads: SharedFlow<TelegramCompletedDownload> = _completedDownloads.asSharedFlow()

    @Volatile private var client: Client? = null
    @Volatile private var waitingForParameters = false
    @Volatile private var ready = false

    private val chatTitles = ConcurrentHashMap<Long, String>()
    @Volatile private var myUserId: Long = 0L

    // Search state, guarded by searchLock.
    private val searchLock = Any()
    private var searchGeneration = 0
    private var currentQuery = ""
    private var audioOffset = ""
    private var docOffset = ""
    private var savedFromId = 0L
    private var audioExhausted = true
    private var docExhausted = true
    private var savedExhausted = true
    private val resultKeys = HashSet<String>()

    @Volatile private var downloadingTrack: TelegramTrack? = null
    @Volatile private var lastDownloadedPath: String? = null
    private val probeSemaphore = Semaphore(3)
    private val probingFileIds = ConcurrentHashMap.newKeySet<Int>()

    val hasApiKeys: Boolean
        get() = (prefs.getString(KEY_API_ID, null)?.toIntOrNull() ?: 0) > 0 &&
            (prefs.getString(KEY_API_HASH, null)?.length ?: 0) >= 16

    /** Creates the single TDLib client if needed. Safe to call repeatedly. */
    fun ensureStarted() {
        if (client != null) return
        synchronized(this) {
            if (client != null) return
            try {
                Client.setLogMessageHandler(1) { _, _ -> }
                client = Client.create({ update -> onUpdate(update) }, null, null)
            } catch (e: Throwable) {
                Timber.e(e, "Telegram: TDLib client creation failed")
                _error.value = "Telegram engine failed to start: ${e.message}"
                _authState.value = TelegramAuthState.ClosedNeedsRestart
            }
        }
    }

    fun saveApiKeys(apiId: String, apiHash: String) {
        val id = apiId.trim().toIntOrNull()
        val hash = apiHash.trim()
        if (id == null || id <= 0 || hash.length < 16) {
            _error.value = "Enter a valid api_id and api_hash from my.telegram.org"
            return
        }
        prefs.edit().putString(KEY_API_ID, id.toString()).putString(KEY_API_HASH, hash).apply()
        _error.value = null
        ensureStarted()
        if (waitingForParameters) sendParameters()
    }

    fun submitPhoneNumber(phone: String) {
        val number = phone.trim().replace(" ", "")
        if (number.length < 8) {
            _error.value = "Enter the phone number with country code"
            return
        }
        prefs.edit().putString(KEY_PHONE, number).apply()
        val settings = TdApi.PhoneNumberAuthenticationSettings()
        settings.authenticationTokens = emptyArray()
        send(TdApi.SetAuthenticationPhoneNumber(number, settings)) { result ->
            if (result is TdApi.Error) _error.value = "Telegram: ${result.message}"
        }
    }

    fun submitCode(code: String) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return
        send(TdApi.CheckAuthenticationCode(trimmed)) { result ->
            if (result is TdApi.Error) _error.value = "Telegram: ${result.message}"
        }
    }

    fun submitPassword(password: String) {
        if (password.isEmpty()) return
        send(TdApi.CheckAuthenticationPassword(password)) { result ->
            if (result is TdApi.Error) _error.value = "Telegram: ${result.message}"
        }
    }

    fun logOut() {
        send(TdApi.LogOut()) { }
    }

    fun clearError() {
        _error.value = null
    }

    // ------------------------------------------------------------------ auth

    private fun onUpdate(update: TdApi.Object) {
        when (update) {
            is TdApi.UpdateAuthorizationState -> onAuthState(update.authorizationState)
            is TdApi.UpdateNewChat -> chatTitles[update.chat.id] = update.chat.title ?: ""
            is TdApi.UpdateFile -> onFileUpdate(update.file)
            else -> Unit
        }
    }

    private fun onAuthState(state: TdApi.AuthorizationState) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                waitingForParameters = true
                if (hasApiKeys) sendParameters()
                else _authState.value = TelegramAuthState.NeedsApiKeys
            }
            is TdApi.AuthorizationStateWaitPhoneNumber ->
                _authState.value = TelegramAuthState.WaitPhoneNumber
            is TdApi.AuthorizationStateWaitCode ->
                _authState.value = TelegramAuthState.WaitCode(state.codeInfo?.phoneNumber ?: "")
            is TdApi.AuthorizationStateWaitPassword ->
                _authState.value = TelegramAuthState.WaitPassword(state.passwordHint ?: "")
            is TdApi.AuthorizationStateWaitRegistration -> {
                _error.value = "Register this number in the official Telegram app first"
                _authState.value = TelegramAuthState.Waiting("Waiting for registration")
            }
            is TdApi.AuthorizationStateReady -> {
                ready = true
                _error.value = null
                _authState.value = TelegramAuthState.Ready
                onReady()
            }
            is TdApi.AuthorizationStateLoggingOut ->
                _authState.value = TelegramAuthState.LoggingOut
            is TdApi.AuthorizationStateClosing, is TdApi.AuthorizationStateClosed -> {
                ready = false
                _authState.value = TelegramAuthState.ClosedNeedsRestart
            }
            else -> _authState.value =
                TelegramAuthState.Waiting(state.javaClass.simpleName)
        }
    }

    private fun sendParameters() {
        if (!waitingForParameters) return
        waitingForParameters = false
        val params = TdApi.SetTdlibParameters().apply {
            useTestDc = false
            databaseDirectory = File(context.filesDir, "tdlib").absolutePath
            filesDirectory = File(context.filesDir, "tdlib-files").absolutePath
            databaseEncryptionKey = ByteArray(0)
            useFileDatabase = true
            useChatInfoDatabase = true
            useMessageDatabase = true
            useSecretChats = false
            apiId = prefs.getString(KEY_API_ID, null)?.toIntOrNull() ?: 0
            apiHash = prefs.getString(KEY_API_HASH, null) ?: ""
            systemLanguageCode = "en"
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}"
            systemVersion = "Android ${Build.VERSION.RELEASE}"
            applicationVersion = "NOIR-T1"
        }
        send(params) { result ->
            if (result is TdApi.Error) {
                waitingForParameters = true
                _authState.value = TelegramAuthState.NeedsApiKeys
                _error.value = if (result.message?.contains("Can't lock file") == true) {
                    "Telegram database is busy. Force-stop the app and reopen it; your keys are fine."
                } else {
                    "Telegram rejected the API keys: ${result.message}"
                }
            }
        }
    }

    private fun onReady() {
        send(TdApi.GetMe()) { result ->
            if (result is TdApi.User) {
                myUserId = result.id
                chatTitles[result.id] = "Saved Messages"
            }
        }
        appScope.launch(Dispatchers.IO) {
            // Load chat list so global search and chat titles are complete.
            for (round in 0 until 20) {
                val result = sendSuspend(TdApi.LoadChats(TdApi.ChatListMain(), 100))
                if (result is TdApi.Error) break
            }
            sendSuspend(TdApi.LoadChats(TdApi.ChatListArchive(), 100))
            cleanupOldDownloads(lastDownloadedPath)
        }
    }

    // ---------------------------------------------------------------- search

    fun search(query: String) {
        if (!ready) return
        val generation: Int
        synchronized(searchLock) {
            generation = ++searchGeneration
            currentQuery = query.trim()
            audioOffset = ""
            docOffset = ""
            savedFromId = 0L
            audioExhausted = false
            docExhausted = false
            savedExhausted = currentQuery.isEmpty()
            resultKeys.clear()
            _results.value = emptyList()
        }
        _searching.value = true
        _searchStatus.value = "Searching Telegram…"
        appScope.launch(Dispatchers.IO) {
            searchPage(generation)
            if (isCurrent(generation) && currentQuery.isNotEmpty()) {
                variantSearches(generation)
                deepChatSweep(generation)
            }
            if (isCurrent(generation)) {
                _searching.value = false
                _searchStatus.value =
                    "${_results.value.size} lossless songs · deep search done"
            }
        }
    }

    fun loadMore() {
        if (!ready || _searching.value) return
        val generation = synchronized(searchLock) { searchGeneration }
        _searching.value = true
        appScope.launch(Dispatchers.IO) {
            searchPage(generation)
            if (isCurrent(generation)) {
                _searching.value = false
                _searchStatus.value = "${_results.value.size} lossless songs"
            }
        }
    }

    private fun isCurrent(generation: Int): Boolean =
        synchronized(searchLock) { generation == searchGeneration }

    private suspend fun searchPage(generation: Int) = coroutineScope {
        val query: String
        val aOffset: String
        val dOffset: String
        val fromId: Long
        val aDone: Boolean
        val dDone: Boolean
        val sDone: Boolean
        synchronized(searchLock) {
            query = currentQuery; aOffset = audioOffset; dOffset = docOffset
            fromId = savedFromId; aDone = audioExhausted; dDone = docExhausted
            sDone = savedExhausted
        }
        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
        if (!aDone) jobs += async {
            globalSearch(generation, TdApi.ChatListMain(), query, aOffset,
                TdApi.SearchMessagesFilterAudio(), isAudio = true, trackOffset = true)
        }
        if (!dDone) jobs += async {
            globalSearch(generation, TdApi.ChatListMain(), query, dOffset,
                TdApi.SearchMessagesFilterDocument(), isAudio = false, trackOffset = true)
        }
        jobs += async {
            globalSearch(generation, TdApi.ChatListArchive(), query, "",
                TdApi.SearchMessagesFilterAudio(), isAudio = true, trackOffset = false)
        }
        jobs += async {
            globalSearch(generation, TdApi.ChatListArchive(), query, "",
                TdApi.SearchMessagesFilterDocument(), isAudio = false, trackOffset = false)
        }
        if (!sDone) jobs += async { savedSearch(generation, query, fromId) }
        jobs.awaitAll()
    }

    private suspend fun globalSearch(
        generation: Int,
        chatList: TdApi.ChatList,
        query: String,
        offset: String,
        filter: TdApi.SearchMessagesFilter,
        isAudio: Boolean,
        trackOffset: Boolean,
    ) {
        val result = sendSuspend(
            TdApi.SearchMessages(chatList, query, offset, PAGE_SIZE, filter, null, 0, 0)
        )
        if (!isCurrent(generation)) return
        if (result is TdApi.FoundMessages) {
            result.messages?.forEach { addTrack(it) }
            if (trackOffset) synchronized(searchLock) {
                val next = result.nextOffset ?: ""
                if (isAudio) {
                    audioOffset = next
                    if (next.isEmpty() || result.messages.isNullOrEmpty()) audioExhausted = true
                } else {
                    docOffset = next
                    if (next.isEmpty() || result.messages.isNullOrEmpty()) docExhausted = true
                }
            }
        } else if (trackOffset) {
            synchronized(searchLock) {
                if (isAudio) audioExhausted = true else docExhausted = true
            }
            if (result is TdApi.Error && query.isNotEmpty()) {
                _error.value = "Telegram search: ${result.message}"
            }
        }
    }

    private suspend fun savedSearch(generation: Int, query: String, fromId: Long) {
        val result = sendSuspend(TdApi.SearchSavedMessages(0, null, query, fromId, 0, PAGE_SIZE))
        if (!isCurrent(generation)) return
        if (result is TdApi.FoundChatMessages) {
            result.messages?.forEach { addTrack(it) }
            synchronized(searchLock) {
                savedFromId = result.nextFromMessageId
                if (result.messages.isNullOrEmpty() || result.nextFromMessageId == 0L) {
                    savedExhausted = true
                }
            }
        } else {
            synchronized(searchLock) { savedExhausted = true }
        }
    }

    /** Movie/album discovery: same query with album/soundtrack/OST suffixes. */
    private suspend fun variantSearches(generation: Int) = coroutineScope {
        val query = synchronized(searchLock) { currentQuery }
        val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
        for (suffix in listOf(" album", " soundtrack", " OST")) {
            for (filter in listOf(
                TdApi.SearchMessagesFilterAudio(),
                TdApi.SearchMessagesFilterDocument(),
            )) {
                jobs += async {
                    val result = sendSuspend(
                        TdApi.SearchMessages(
                            TdApi.ChatListMain(), query + suffix, "", PAGE_SIZE, filter, null, 0, 0
                        )
                    )
                    if (isCurrent(generation) && result is TdApi.FoundMessages) {
                        result.messages?.forEach { addTrack(it) }
                    }
                }
            }
        }
        jobs.awaitAll()
    }

    /** Per-chat sweep so songs inside groups are not missed by global search. */
    private suspend fun deepChatSweep(generation: Int) {
        val query = synchronized(searchLock) { currentQuery }
        val chatIds = LinkedHashSet<Long>()
        for (list in listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())) {
            val result = sendSuspend(TdApi.GetChats(list, 1000))
            if (result is TdApi.Chats) result.chatIds?.forEach { chatIds += it }
        }
        if (!isCurrent(generation) || chatIds.isEmpty()) return
        val semaphore = Semaphore(8)
        var done = 0
        coroutineScope {
            chatIds.map { chatId ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        if (!isCurrent(generation)) return@withPermit
                        for (filter in listOf(
                            TdApi.SearchMessagesFilterAudio(),
                            TdApi.SearchMessagesFilterDocument(),
                        )) {
                            val result = sendSuspend(
                                TdApi.SearchChatMessages(
                                    chatId, null, query, null, 0, 0, PAGE_SIZE, filter
                                )
                            )
                            if (isCurrent(generation) && result is TdApi.FoundChatMessages) {
                                result.messages?.forEach { addTrack(it) }
                            }
                        }
                        synchronized(searchLock) {
                            done++
                            if (done % 20 == 0 || done == chatIds.size) {
                                _searchStatus.value =
                                    "Deep search $done/${chatIds.size} chats · ${_results.value.size} songs"
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun addTrack(message: TdApi.Message) {
        val key = "${message.chatId}:${message.id}"
        synchronized(searchLock) { if (key in resultKeys) return }
        val track = parseTrack(message) ?: return
        // Hide songs under 400 kbps when size and duration are known.
        val kbps = track.bitrateKbps
        if (kbps != null && kbps < 400) return
        synchronized(searchLock) {
            if (!resultKeys.add(key)) return
            _results.value = (_results.value + track).sortedByDescending { it.date }
        }
        if (track.chatTitle.isEmpty()) fetchChatTitle(track)
        if (track.needsCodecCheck) probeM4a(track)
    }

    private fun parseTrack(message: TdApi.Message): TelegramTrack? {
        val chatTitle = chatTitles[message.chatId] ?: ""
        return when (val content = message.content) {
            is TdApi.MessageAudio -> {
                val audio = content.audio ?: return null
                val file = audio.audio ?: return null
                if (!isLossless(audio.fileName, audio.mimeType)) return null
                TelegramTrack(
                    chatId = message.chatId,
                    messageId = message.id,
                    fileId = file.id,
                    title = audio.title?.takeIf { it.isNotBlank() }
                        ?: stripExtension(audio.fileName ?: ""),
                    performer = audio.performer ?: "",
                    fileName = audio.fileName ?: "",
                    mimeType = audio.mimeType ?: "",
                    sizeBytes = if (file.size > 0) file.size else file.expectedSize,
                    durationSec = audio.duration,
                    date = message.date,
                    chatTitle = chatTitle,
                    format = formatOf(audio.fileName, audio.mimeType),
                    needsCodecCheck = (audio.fileName ?: "").lowercase().endsWith(".m4a"),
                )
            }
            is TdApi.MessageDocument -> {
                val doc = content.document ?: return null
                val file = doc.document ?: return null
                if (!isLossless(doc.fileName, doc.mimeType)) return null
                TelegramTrack(
                    chatId = message.chatId,
                    messageId = message.id,
                    fileId = file.id,
                    title = stripExtension(doc.fileName ?: ""),
                    performer = "",
                    fileName = doc.fileName ?: "",
                    mimeType = doc.mimeType ?: "",
                    sizeBytes = if (file.size > 0) file.size else file.expectedSize,
                    durationSec = 0,
                    date = message.date,
                    chatTitle = chatTitle,
                    format = formatOf(doc.fileName, doc.mimeType),
                    needsCodecCheck = (doc.fileName ?: "").lowercase().endsWith(".m4a"),
                )
            }
            else -> null
        }
    }

    private fun fetchChatTitle(track: TelegramTrack) {
        send(TdApi.GetChat(track.chatId)) { result ->
            if (result is TdApi.Chat) {
                val title = result.title ?: ""
                chatTitles[track.chatId] = title
                synchronized(searchLock) {
                    _results.value = _results.value.map {
                        if (it.chatId == track.chatId && it.chatTitle.isEmpty()) {
                            it.copy(chatTitle = title)
                        } else it
                    }
                }
            }
        }
    }

    /**
     * .m4a is kept only when a 512 KB header probe proves ALAC or Dolby
     * Atmos E-AC3; AAC is removed (TG Music rule).
     */
    private fun probeM4a(track: TelegramTrack) {
        if (!probingFileIds.add(track.fileId)) return
        appScope.launch(Dispatchers.IO) {
            probeSemaphore.withPermit {
                try {
                    val fileResult = sendSuspend(TdApi.GetFile(track.fileId))
                    var path = (fileResult as? TdApi.File)?.local?.path ?: ""
                    val prefix = (fileResult as? TdApi.File)?.local?.downloadedPrefixSize ?: 0L
                    if (path.isEmpty() || prefix < 64 * 1024) {
                        val dl = sendSuspend(
                            TdApi.DownloadFile(track.fileId, 8, 0, PROBE_BYTES, false)
                        )
                        if (dl is TdApi.File) path = dl.local?.path ?: path
                    }
                    // DownloadFile returns once the download starts; poll briefly.
                    var waited = 0
                    while (waited < 25_000) {
                        val f = sendSuspend(TdApi.GetFile(track.fileId)) as? TdApi.File
                        val local = f?.local
                        if (local != null && local.path.isNotEmpty()) {
                            path = local.path
                            if (local.isDownloadingCompleted ||
                                local.downloadedPrefixSize >= PROBE_BYTES ||
                                (!local.isDownloadingActive && local.downloadedPrefixSize > 0)
                            ) break
                        }
                        kotlinx.coroutines.delay(500)
                        waited += 500
                    }
                    if (path.isEmpty()) return@withPermit
                    val header = File(path).inputStream().use { input ->
                        val buffer = ByteArray(PROBE_BYTES.toInt())
                        var read = 0
                        while (read < buffer.size) {
                            val n = input.read(buffer, read, buffer.size - read)
                            if (n < 0) break
                            read += n
                        }
                        buffer.copyOf(read)
                    }
                    val text = String(header, Charsets.ISO_8859_1)
                    when {
                        "ec-3" in text -> updateTrackFormat(track.key, "Dolby Atmos (E-AC3)")
                        "alac" in text -> updateTrackFormat(track.key, "ALAC")
                        "mp4a" in text -> synchronized(searchLock) {
                            resultKeys.remove(track.key)
                            _results.value = _results.value.filterNot { it.key == track.key }
                        }
                        else -> Unit // Unproven .m4a stays, labelled M4A.
                    }
                } catch (e: Exception) {
                    Timber.w(e, "Telegram: .m4a probe failed for %s", track.fileName)
                } finally {
                    probingFileIds.remove(track.fileId)
                }
            }
        }
    }

    private fun updateTrackFormat(key: String, format: String) {
        synchronized(searchLock) {
            _results.value = _results.value.map {
                if (it.key == key) it.copy(format = format, needsCodecCheck = false) else it
            }
        }
    }

    // -------------------------------------------------------------- download

    /** Download-then-play (T1): fetches the whole file, then emits completion. */
    fun downloadForPlayback(track: TelegramTrack) {
        if (!track.isPlayable) {
            reportError(
                "${track.format} cannot be played by PixelPlayer yet " +
                    "(no DSD/APE/WavPack/TTA decoder). FLAC, WAV, AIFF, ALAC and Atmos play."
            )
            return
        }
        val previous = downloadingTrack
        if (previous != null && previous.fileId != track.fileId) {
            send(TdApi.CancelDownloadFile(previous.fileId, false)) { }
        }
        downloadingTrack = track
        _error.value = null
        _playbackStatus.value = "Downloading ${track.title}…"
        _download.value = TelegramDownload(track.key, track.title, 0f, 0L, track.sizeBytes)
        appScope.launch(Dispatchers.IO) {
            val existing = sendSuspend(TdApi.GetFile(track.fileId)) as? TdApi.File
            val local = existing?.local
            if (local != null && local.isDownloadingCompleted && local.path.isNotEmpty()) {
                finishDownload(track, local.path)
                return@launch
            }
            // Synchronous download: the callback fires only when the file is
            // complete (progress still arrives via UpdateFile). The previous
            // asynchronous call relied solely on an UpdateFile completion
            // event, which can be missed if the file finished between the
            // GetFile check and the download request.
            val result = sendSuspend(TdApi.DownloadFile(track.fileId, 32, 0, 0, true))
            when (result) {
                is TdApi.Error -> {
                    if (downloadingTrack?.fileId == track.fileId) {
                        downloadingTrack = null
                        _download.value = null
                        reportError("Telegram download failed: ${result.message}")
                    }
                }
                is TdApi.File -> {
                    val done = result.local
                    if (done != null && done.isDownloadingCompleted && done.path.isNotEmpty()) {
                        finishDownload(track, done.path)
                    } else {
                        // Fall back to polling GetFile until TDLib reports completion.
                        var waited = 0
                        var completedPath: String? = null
                        while (waited < 10 * 60_000 && downloadingTrack?.fileId == track.fileId) {
                            kotlinx.coroutines.delay(1_000)
                            waited += 1_000
                            val f = sendSuspend(TdApi.GetFile(track.fileId)) as? TdApi.File
                            val l = f?.local
                            if (l != null && l.isDownloadingCompleted && l.path.isNotEmpty()) {
                                completedPath = l.path
                                break
                            }
                            if (l != null && !l.isDownloadingActive && waited > 5_000) break
                        }
                        if (completedPath != null) {
                            finishDownload(track, completedPath)
                        } else if (downloadingTrack?.fileId == track.fileId) {
                            downloadingTrack = null
                            _download.value = null
                            reportError(
                                "Download did not complete for ${track.title}. " +
                                    "Check connection/storage and tap again."
                            )
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun onFileUpdate(file: TdApi.File) {
        val track = downloadingTrack ?: return
        if (file.id != track.fileId) return
        val local = file.local ?: return
        val total = when {
            file.size > 0 -> file.size
            file.expectedSize > 0 -> file.expectedSize
            else -> track.sizeBytes
        }
        if (local.isDownloadingCompleted && local.path.isNotEmpty()) {
            finishDownload(track, local.path)
        } else {
            _download.value = TelegramDownload(
                trackKey = track.key,
                title = track.title,
                progress = if (total > 0) {
                    (local.downloadedSize.toFloat() / total).coerceIn(0f, 1f)
                } else 0f,
                downloadedBytes = local.downloadedSize,
                totalBytes = total,
            )
        }
    }

    private fun finishDownload(track: TelegramTrack, path: String) {
        if (downloadingTrack != null && downloadingTrack?.fileId != track.fileId) return
        val file = File(path)
        if (!file.isFile || file.length() <= 0L) {
            downloadingTrack = null
            _download.value = null
            reportError("Downloaded file is missing or empty: ${track.title} ($path)")
            return
        }
        downloadingTrack = null
        lastDownloadedPath = path
        _download.value = null
        _playbackStatus.value = "Downloaded ${track.title} — starting playback…"
        appScope.launch(Dispatchers.IO) { cleanupOldDownloads(path) }
        _completedDownloads.tryEmit(TelegramCompletedDownload(track, path))
    }

    /**
     * Storage must not accumulate songs (TG Music 8.6/8.7): delete song-sized
     * files except the one kept. Never touches top-level files in the tdlib
     * database directory, so the login session is safe.
     */
    private fun cleanupOldDownloads(keepPath: String?) {
        try {
            deleteRecursive(File(context.filesDir, "tdlib-files"), keepPath)
            File(context.filesDir, "tdlib").listFiles()?.forEach { child ->
                if (child.isDirectory) deleteRecursive(child, keepPath)
            }
            client?.send(
                TdApi.OptimizeStorage(
                    200L * 1024 * 1024, 0, 0, 0, null, null, null, true, 0
                )
            ) { }
        } catch (e: Exception) {
            Timber.w(e, "Telegram: download cleanup failed")
        }
    }

    private fun deleteRecursive(file: File, keepPath: String?) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursive(it, keepPath) }
        } else if (file.absolutePath != keepPath && file.length() > 1024 * 1024) {
            file.delete()
        }
    }

    // ----------------------------------------------------------------- utils

    private fun send(function: TdApi.Function<*>, handler: (TdApi.Object) -> Unit) {
        val c = client
        if (c == null) {
            ensureStarted()
            client?.send(function) { result -> handler(result) }
        } else {
            c.send(function) { result -> handler(result) }
        }
    }

    private suspend fun sendSuspend(function: TdApi.Function<*>): TdApi.Object =
        suspendCancellableCoroutine { continuation ->
            send(function) { result ->
                if (continuation.isActive) continuation.resume(result)
            }
        }

    private fun stripExtension(fileName: String): String =
        fileName.substringBeforeLast('.', fileName).ifBlank { fileName }

    private fun formatOf(fileName: String?, mimeType: String?): String {
        val ext = (fileName ?: "").substringAfterLast('.', "").uppercase()
        return when {
            ext.isNotEmpty() -> ext
            (mimeType ?: "").contains("flac", ignoreCase = true) -> "FLAC"
            else -> "Lossless"
        }
    }

    private fun isLossless(fileName: String?, mimeType: String?): Boolean {
        val name = (fileName ?: "").lowercase()
        if (LOSSY_EXT.any { name.endsWith(it) }) return false
        if (LOSSLESS_EXT.any { name.endsWith(it) }) return true
        val mime = (mimeType ?: "").lowercase()
        return listOf("flac", "wav", "aiff", "alac", "ape", "wavpack", "dsd", "x-tta")
            .any { it in mime }
    }

    companion object {
        private const val PREFS_NAME = "telegram_prefs"
        private const val KEY_API_ID = "api_id"
        private const val KEY_API_HASH = "api_hash"
        private const val KEY_PHONE = "phone"
        private const val PAGE_SIZE = 100
        private const val PROBE_BYTES = 512L * 1024
        private val LOSSLESS_EXT = listOf(
            ".flac", ".wav", ".wave", ".aiff", ".aif", ".alac", ".ape", ".wv",
            ".dsf", ".dff", ".tta", ".mka", ".m4a",
        )
        private val LOSSY_EXT = listOf(
            ".mp3", ".aac", ".ogg", ".oga", ".opus", ".wma", ".amr", ".m4b",
            ".mp2", ".ac3", ".dts",
        )
    }
}
