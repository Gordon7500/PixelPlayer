package com.pixel.player.presentation.telegram

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.pixel.player.R
import com.pixel.player.data.telegram.TelegramAuthState
import com.pixel.player.data.model.AudioOutputMode
import com.pixel.player.data.telegram.TelegramTrack
import com.pixel.player.presentation.components.CollapsibleTopBarScreen
import com.pixel.player.presentation.components.MiniPlayerHeight
import com.pixel.player.presentation.components.screenContentPadding
import com.pixel.player.presentation.navigation.rememberBackAction
import com.pixel.player.presentation.viewmodel.PlayerViewModel

/**
 * Telegram lossless source (T1): API-key entry, phone/code/password sign-in,
 * global + deep search across groups, download-then-play through the
 * existing PixelPlayer player. Uses theme tokens only, so NOIR applies.
 */
@Composable
fun TelegramScreen(
    navController: NavController,
    playerViewModel: PlayerViewModel,
    viewModel: TelegramViewModel = hiltViewModel(),
) {
    val authState by viewModel.authState.collectAsStateWithLifecycle()
    val results by viewModel.results.collectAsStateWithLifecycle()
    val searching by viewModel.searching.collectAsStateWithLifecycle()
    val searchStatus by viewModel.searchStatus.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val download by viewModel.download.collectAsStateWithLifecycle()
    val playbackStatus by viewModel.playbackStatus.collectAsStateWithLifecycle()
    val audioOutputMode by viewModel.audioOutputMode
        .collectAsStateWithLifecycle(initialValue = AudioOutputMode.SYSTEM_DEFAULT)

    LaunchedEffect(playerViewModel, viewModel) {
        viewModel.playRequests.collect { song ->
            playerViewModel.playSongs(
                songsToPlay = listOf(song),
                startSong = song,
                queueName = "Telegram",
                startUnshuffled = true,
                mixWithLibrary = false,
            )
        }
    }

    val lazyListState = rememberLazyListState()
    val bottomPadding = MiniPlayerHeight +
        WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 24.dp

    CollapsibleTopBarScreen(
        title = stringResource(R.string.telegram_title),
        onBackClick = rememberBackAction(navController),
        lazyListState = lazyListState,
    ) { topBar ->
        LazyColumn(
            state = lazyListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = screenContentPadding(
                topBar = topBar, top = 8.dp, bottom = bottomPadding
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "subtitle") {
                Text(
                    text = stringResource(R.string.telegram_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item(key = "bit_perfect_usb") {
                BitPerfectUsbCard(
                    enabled = audioOutputMode == AudioOutputMode.BIT_PERFECT_USB,
                    supported = viewModel.bitPerfectUsbSupported,
                    androidVersion = viewModel.androidVersion,
                    onToggle = viewModel::setBitPerfectUsb,
                )
            }
            playbackStatus?.let { status ->
                item(key = "playback_status") {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }
            error?.let { message ->
                item(key = "error") {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = viewModel::clearError) {
                                Text(stringResource(R.string.cancel))
                            }
                        }
                    }
                }
            }
            download?.let { current ->
                item(key = "download") {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = stringResource(
                                    R.string.telegram_downloading,
                                    current.title,
                                    (current.progress * 100).toInt(),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            LinearProgressIndicator(
                                progress = { current.progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                            )
                        }
                    }
                }
            }

            when (val state = authState) {
                TelegramAuthState.NotStarted, is TelegramAuthState.Waiting,
                TelegramAuthState.LoggingOut -> item(key = "waiting") {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = stringResource(R.string.telegram_waiting),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TelegramAuthState.NeedsApiKeys -> item(key = "api_keys") {
                    ApiKeysCard(onSave = viewModel::saveApiKeys)
                }
                TelegramAuthState.WaitPhoneNumber -> item(key = "phone") {
                    SingleFieldCard(
                        title = stringResource(R.string.telegram_phone_title),
                        body = stringResource(R.string.telegram_phone_body),
                        label = stringResource(R.string.telegram_phone),
                        button = stringResource(R.string.telegram_send_code),
                        keyboardType = KeyboardType.Phone,
                        onSubmit = viewModel::submitPhoneNumber,
                    )
                }
                is TelegramAuthState.WaitCode -> item(key = "code") {
                    SingleFieldCard(
                        title = stringResource(R.string.telegram_code_title),
                        body = state.phoneNumber,
                        label = stringResource(R.string.telegram_code),
                        button = stringResource(R.string.telegram_verify),
                        keyboardType = KeyboardType.Number,
                        onSubmit = viewModel::submitCode,
                    )
                }
                is TelegramAuthState.WaitPassword -> item(key = "password") {
                    SingleFieldCard(
                        title = stringResource(R.string.telegram_password_title),
                        body = state.hint,
                        label = stringResource(R.string.telegram_password),
                        button = stringResource(R.string.telegram_unlock),
                        keyboardType = KeyboardType.Password,
                        isPassword = true,
                        onSubmit = viewModel::submitPassword,
                    )
                }
                TelegramAuthState.ClosedNeedsRestart -> item(key = "closed") {
                    Text(
                        text = stringResource(R.string.telegram_closed),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                TelegramAuthState.Ready -> {
                    item(key = "search") {
                        SearchCard(
                            searching = searching,
                            status = searchStatus,
                            onSearch = viewModel::search,
                            onLogOut = viewModel::logOut,
                        )
                    }
                    if (results.isEmpty() && !searching) {
                        item(key = "empty") {
                            Text(
                                text = stringResource(R.string.telegram_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                    items(results, key = { it.key }) { track ->
                        TelegramTrackRow(
                            track = track,
                            downloading = download?.trackKey == track.key,
                            onClick = { viewModel.play(track) },
                        )
                    }
                    if (results.isNotEmpty()) {
                        item(key = "load_more") {
                            TextButton(
                                onClick = viewModel::loadMore,
                                enabled = !searching,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            ) {
                                Text(stringResource(R.string.telegram_load_more))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BitPerfectUsbCard(
    enabled: Boolean,
    supported: Boolean,
    androidVersion: Int,
    onToggle: (Boolean) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.telegram_bit_perfect_usb),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (supported) {
                        stringResource(R.string.telegram_bit_perfect_usb_supported)
                    } else {
                        stringResource(
                            R.string.telegram_bit_perfect_usb_unsupported,
                            androidVersion,
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun CardColumn(content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { content() }
    }
}

@Composable
private fun ApiKeysCard(onSave: (String, String) -> Unit) {
    var apiId by rememberSaveable { mutableStateOf("") }
    var apiHash by rememberSaveable { mutableStateOf("") }
    CardColumn {
        Text(
            text = stringResource(R.string.telegram_api_keys_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.telegram_api_keys_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = apiId,
            onValueChange = { apiId = it },
            label = { Text(stringResource(R.string.telegram_api_id)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = apiHash,
            onValueChange = { apiHash = it },
            label = { Text(stringResource(R.string.telegram_api_hash)) },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onSave(apiId, apiHash) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.telegram_save_keys))
        }
    }
}

@Composable
private fun SingleFieldCard(
    title: String,
    body: String,
    label: String,
    button: String,
    keyboardType: KeyboardType,
    isPassword: Boolean = false,
    onSubmit: (String) -> Unit,
) {
    var value by rememberSaveable { mutableStateOf("") }
    CardColumn {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (body.isNotBlank()) {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text(label) },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (isPassword) {
                PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onSubmit(value) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(button)
        }
    }
}

@Composable
private fun SearchCard(
    searching: Boolean,
    status: String,
    onSearch: (String) -> Unit,
    onLogOut: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    CardColumn {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text(stringResource(R.string.telegram_search_hint)) },
            leadingIcon = {
                Icon(Icons.Rounded.Search, contentDescription = null)
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { onSearch(query) },
                enabled = !searching,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.telegram_search))
            }
            TextButton(onClick = onLogOut) {
                Text(stringResource(R.string.telegram_logout))
            }
        }
        if (searching) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (status.isNotBlank()) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(R.string.telegram_download_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TelegramTrackRow(
    track: TelegramTrack,
    downloading: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clickable(enabled = !downloading, onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = track.title.ifBlank { track.fileName },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val artistLine = listOf(track.performer, track.chatTitle)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            if (artistLine.isNotBlank()) {
                Text(
                    text = artistLine,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!track.isPlayable) {
                Text(
                    text = stringResource(R.string.telegram_unplayable, track.format),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = qualityLine(track),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun qualityLine(track: TelegramTrack): String {
    val parts = mutableListOf<String>()
    parts += if (track.needsCodecCheck) "${track.format} · checking codec…" else track.format
    track.bitrateKbps?.let { parts += "$it kbps" }
    if (track.sizeBytes > 0) parts += formatSize(track.sizeBytes)
    if (track.durationSec > 0) parts += formatDuration(track.durationSec)
    return parts.joinToString(" · ")
}

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) "%.2f GB".format(mb / 1024) else "%.1f MB".format(mb)
}

private fun formatDuration(totalSec: Int): String {
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return "%d:%02d".format(minutes, seconds)
}
