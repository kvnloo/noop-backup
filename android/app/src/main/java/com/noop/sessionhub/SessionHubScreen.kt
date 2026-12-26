package com.noop.sessionhub

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.noop.NoopApplication
import com.noop.R
import com.noop.ble.WhoopConnectionService
import com.noop.ui.Metrics
import com.noop.ui.NoopButton
import com.noop.ui.NoopButtonKind
import com.noop.ui.NoopType
import com.noop.ui.ScreenScaffold
import com.noop.ui.SettingsCard
import kotlinx.coroutines.launch

@Composable
internal fun SessionHubScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as NoopApplication
    val controller = app.sessionHub
    val settings by controller.settings.collectAsState()
    val status by controller.status.collectAsState()
    val links by app.sourceCoordinator.deviceLinks.collectAsState(initial = emptyMap())
    val scope = rememberCoroutineScope()
    var names by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf(HubSave.OK) }

    LaunchedEffect(controller) {
        ready = controller.load()
        address = controller.settings.value.address
    }
    LaunchedEffect(links.keys) {
        names = runCatching { app.deviceRegistry.all().associate { it.id to (it.nickname?.takeIf(String::isNotBlank) ?: it.model.ifBlank { it.brand }) } }
            .getOrDefault(emptyMap())
    }

    ScreenScaffold(title = stringResource(R.string.session_hub_title)) {
        SettingsCard(icon = Icons.Filled.CloudSync, title = stringResource(R.string.session_hub_title),
            blurb = stringResource(R.string.session_hub_disclosure)) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.screenRowSpacing)) {
                OutlinedTextField(address, { address = it; result = HubSave.OK }, Modifier.fillMaxWidth(),
                    enabled = ready && !busy && !settings.enabled, singleLine = true,
                    label = { Text(stringResource(R.string.session_hub_address)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrect = false))
                OutlinedTextField(token, { token = it; result = HubSave.OK }, Modifier.fillMaxWidth(),
                    enabled = ready && !busy && !settings.enabled, singleLine = true,
                    label = { Text(stringResource(if (settings.hasToken) R.string.session_hub_token_saved else R.string.session_hub_token)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrect = false))
                NoopButton(
                    text = stringResource(if (settings.enabled) R.string.session_hub_stop else R.string.session_hub_start),
                    kind = NoopButtonKind.Secondary, fullWidth = true, enabled = ready && !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            if (settings.enabled) result = controller.stop()
                            else {
                                result = controller.start(address, token)
                                if (result == HubSave.OK) {
                                    token = ""
                                    address = controller.settings.value.address
                                    WhoopConnectionService.start(context)
                                }
                            }
                            busy = false
                        }
                    },
                )
                if (settings.enabled && status.phase == HubPhase.WAITING_FOR_SERVICE) {
                    NoopButton(text = stringResource(R.string.session_hub_resume), kind = NoopButtonKind.Secondary,
                        fullWidth = true, onClick = { WhoopConnectionService.start(context) })
                }
                val message = when (result) {
                    HubSave.OK -> null
                    HubSave.ADDRESS -> R.string.session_hub_error_address
                    HubSave.TOKEN -> R.string.session_hub_error_token
                    HubSave.STORAGE -> R.string.session_hub_error_save
                }
                message?.let { Text(stringResource(it), style = NoopType.footnote) }
                val phase = when (status.phase) {
                    HubPhase.OFF -> R.string.session_hub_off
                    HubPhase.WAITING_FOR_SERVICE -> R.string.session_hub_waiting_service
                    HubPhase.WAITING_FOR_SAMPLES -> R.string.session_hub_waiting
                    HubPhase.SENDING -> R.string.session_hub_sending
                    HubPhase.LIVE -> R.string.session_hub_live
                    HubPhase.RETRYING -> R.string.session_hub_retrying
                    HubPhase.STORAGE_ERROR -> R.string.session_hub_error_save
                    HubPhase.SENDER_ERROR -> R.string.session_hub_error_sender
                }
                Text(stringResource(phase), style = NoopType.footnote)
                status.responseCode?.let { Text(stringResource(R.string.session_hub_http_code, it), style = NoopType.footnote) }
                if (settings.enabled) Text(stringResource(R.string.session_hub_drops, status.dropped), style = NoopType.footnote)
            }
        }
        SettingsCard(icon = Icons.Filled.CloudSync, title = stringResource(R.string.session_hub_devices),
            blurb = stringResource(R.string.session_hub_devices_detail)) {
            Column(verticalArrangement = Arrangement.spacedBy(Metrics.screenRowSpacing)) {
                if (links.isEmpty()) Text(stringResource(R.string.session_hub_no_devices), style = NoopType.footnote)
                for ((id, link) in links) {
                    val device = status.devices[id]
                    val connection = link.note ?: stringResource(if (link.connected) R.string.session_hub_connected else R.string.session_hub_disconnected)
                    Text("${names[id] ?: id} · $connection", style = NoopType.footnote)
                    if (settings.enabled) {
                        val kinds = device?.kinds.orEmpty().sorted().joinToString().ifEmpty { "—" }
                        Text(stringResource(R.string.session_hub_device_counts, device?.delivered ?: 0L,
                            device?.dropped ?: 0L, kinds), style = NoopType.footnote)
                    }
                }
            }
        }
    }
}
