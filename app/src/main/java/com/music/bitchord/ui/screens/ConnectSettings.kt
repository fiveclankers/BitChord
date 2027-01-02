package com.music.bitchord.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.connect.ConnectSessionPolicy
import com.music.bitchord.connect.LanConnect
import com.music.bitchord.connect.PairedDevice
import com.music.bitchord.data.apple.AppleMusicConfig
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.components.QrCode
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.launch

/**
 * BitChord Connect status on Network and in Settings: the PCs this
 * phone plays with, and how many of them are here right now.
 */
@Composable
internal fun ConnectSettingsRow(onClick: () -> Unit) {
    val enabled by LanConnect.enabled.collectAsStateWithLifecycle()
    val peers by LanConnect.peers.collectAsStateWithLifecycle()
    val paired by LanConnect.paired.collectAsStateWithLifecycle()
    SettingsRow(
        icon = Icons.Rounded.Laptop,
        title = stringResource(R.string.connect_to_pc),
        subtitle = when {
            !enabled -> stringResource(R.string.connect_off)
            peers.isNotEmpty() -> stringResource(R.string.connect_connected_to, peers.joinToString { it.name })
            paired.isNotEmpty() -> stringResource(R.string.connect_paired_count, paired.size)
            else -> stringResource(R.string.connect_subtitle)
        },
        onClick = onClick,
    )
}

/**
 * Settings → Connect to PC: whether Sonora on this network
 * can find this phone, what it calls the phone, and the PCs paired with it.
 *
 * Pairing starts on the PC (Devices → Pair a phone): the phone is the one that
 * listens, so it is the PC that knows where to knock. The code it shows comes
 * up here as an alert, from anywhere in the app.
 */
@Composable
fun ConnectScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val enabled by LanConnect.enabled.collectAsStateWithLifecycle()
    val name by LanConnect.name.collectAsStateWithLifecycle()
    val peers by LanConnect.peers.collectAsStateWithLifecycle()
    val paired by LanConnect.paired.collectAsStateWithLifecycle()
    val speakerPeer by LanConnect.speakerPeer.collectAsStateWithLifecycle()
    val independentMode by LanConnect.independentMode.collectAsStateWithLifecycle()
    val applePairedEnabled by AppleMusicConfig.pairedSonoraEnabled.collectAsStateWithLifecycle()
    val appleAutoRoute by AppleMusicConfig.autoRouteToSonora.collectAsStateWithLifecycle()
    val applePreferredPeerId by AppleMusicConfig.preferredPeerId.collectAsStateWithLifecycle()
    // Read so an addon added from a PC's list shows as Added straight away.
    @Suppress("UNUSED_VARIABLE")
    val sources by com.music.bitchord.data.sources.SourceRegistry.configs.collectAsStateWithLifecycle()
    var editingName by remember { mutableStateOf<String?>(null) }
    var pairLink by remember { mutableStateOf("") }
    var pairBusy by remember { mutableStateOf(false) }
    var pairStatus by remember { mutableStateOf<String?>(null) }
    var pairIsError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val localEndpoint by LanConnect.localEndpointState.collectAsStateWithLifecycle()

    val submitPairLink: () -> Unit = {
        val raw = pairLink.trim()
        val invite = LanConnect.parsePairText(raw)
        if (invite == null) {
            pairIsError = true
            pairStatus = "Enter a valid bitchord-connect://pair?… link."
        } else if (!pairBusy) {
            val targetLabel = invite.name?.takeIf { it.isNotBlank() } ?: invite.host
            pairBusy = true
            pairIsError = false
            pairStatus = "Connecting to $targetLabel…"
            scope.launch {
                LanConnect.knockPc(invite.host, invite.port, invite.token).fold(
                    onSuccess = {
                        pairIsError = false
                        pairStatus = "Pairing request sent to $targetLabel. Check that the codes match."
                        pairLink = ""
                    },
                    onFailure = { error ->
                        pairIsError = true
                        pairStatus = error.message?.takeIf { it.isNotBlank() }
                            ?: "Couldn't reach $targetLabel."
                    },
                )
                pairBusy = false
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.connect_to_pc))

        SettingsGroup {
            SettingsRow(
                icon = SfIcons.Wifi,
                title = stringResource(R.string.connect_visible),
                subtitle = stringResource(R.string.connect_visible_subtitle),
                trailing = { IosSwitch(checked = enabled, onCheckedChange = LanConnect::setEnabled) },
                onClick = { LanConnect.setEnabled(!enabled) },
            )
            RowDivider()
            val editing = editingName
            if (editing == null) {
                SettingsRow(
                    icon = SfIcons.Phone,
                    title = stringResource(R.string.connect_this_phone),
                    value = name,
                    onClick = { editingName = name },
                )
            } else {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    PillTextField(
                        value = editing,
                        onValueChange = { editingName = it.take(60) },
                        placeholder = stringResource(R.string.connect_this_phone),
                    )
                    TextButton(onClick = {
                        LanConnect.rename(editing.takeIf { it.isNotBlank() })
                        editingName = null
                    }) { Text(stringResource(R.string.save)) }
                }
            }
        }

        SettingsGroup(header = stringResource(R.string.connect_your_pcs)) {
            if (paired.isEmpty()) {
                SettingsRow(
                    icon = Icons.Rounded.Computer,
                    title = stringResource(R.string.connect_no_pcs),
                    subtitle = stringResource(R.string.connect_how_to_pair),
                )
            } else {
                paired.forEachIndexed { index, device ->
                    if (index > 0) RowDivider()
                    val peer = peers.firstOrNull { it.id == device.id }
                    val isControlling = speakerPeer == device.id
                    val canRejoin = !isControlling && peer != null &&
                        ConnectSessionPolicy.isAttachableDesktopState(peer.state)
                    PairedRow(
                        device = device,
                        addons = peer?.addons.orEmpty(),
                        subtitle = when {
                            isControlling -> stringResource(R.string.connect_playing_on, peer?.name ?: device.name)
                            peer != null -> peer.state?.track?.takeIf { peer.state?.active == true }
                                ?.let { stringResource(R.string.connect_peer_playing, it.title) }
                                ?: stringResource(R.string.connect_peer_connected)
                            else -> stringResource(R.string.connect_peer_away)
                        },
                        actionLabel = when {
                            isControlling -> "Play here"
                            canRejoin -> "Control"
                            else -> null
                        },
                        onAction = when {
                            isControlling -> ({ LanConnect.leavePeer(resumeHere = true) })
                            canRejoin -> ({ LanConnect.followPeerExplicit(device.id) })
                            else -> null
                        },
                    )
                }
                RowDivider()
                SettingsRow(
                    icon = SfIcons.Phone,
                    title = "Independent playback",
                    subtitle = "Play different songs on this phone and your PC at the same time",
                    trailing = {
                        IosSwitch(
                            checked = independentMode,
                            onCheckedChange = { on ->
                                if (on) LanConnect.enterIndependentMode() else LanConnect.exitIndependentMode()
                            },
                        )
                    },
                    onClick = {
                        if (independentMode) LanConnect.exitIndependentMode() else LanConnect.enterIndependentMode()
                    },
                )
            }
        }

        val activeSpeakerPeer = peers.firstOrNull { it.id == speakerPeer }
        val preferredPairedDevice = applePreferredPeerId?.let { id -> paired.firstOrNull { it.id == id } }
        val targetSonoraPeer = AppleMusicConfig.resolveTargetPeerId(
            connectedPeerIds = peers.map { it.id },
            pairedSonoraEnabled = true,
            preferredPeerId = applePreferredPeerId,
        )?.let { targetId -> peers.firstOrNull { it.id == targetId } }
        val activeTrackIsApple = activeSpeakerPeer?.state?.source == "Apple Music"

        SettingsGroup(
            header = stringResource(R.string.apple_music_sonora_header),
            footer = stringResource(R.string.apple_music_sonora_footer),
        ) {
            SettingsRow(
                icon = SfIcons.GraphicEq,
                title = stringResource(R.string.apple_music_sonora_enable),
                subtitle = stringResource(R.string.apple_music_sonora_enable_subtitle),
                trailing = {
                    IosSwitch(
                        checked = applePairedEnabled,
                        onCheckedChange = { AppleMusicConfig.setPairedSonoraEnabled(it) },
                    )
                },
                onClick = { AppleMusicConfig.setPairedSonoraEnabled(!applePairedEnabled) },
            )
            if (applePairedEnabled) {
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.Laptop,
                    title = stringResource(R.string.apple_music_sonora_auto_route),
                    subtitle = stringResource(R.string.apple_music_sonora_auto_route_subtitle),
                    trailing = {
                        IosSwitch(
                            checked = appleAutoRoute,
                            onCheckedChange = { on ->
                                if (on) LanConnect.clearLocalOverride()
                                AppleMusicConfig.setAutoRouteToSonora(on)
                            },
                        )
                    },
                    onClick = {
                        val next = !appleAutoRoute
                        if (next) LanConnect.clearLocalOverride()
                        AppleMusicConfig.setAutoRouteToSonora(next)
                    },
                )
                if (paired.isNotEmpty()) {
                    RowDivider()
                    val selectedName = preferredPairedDevice?.name
                        ?: stringResource(R.string.apple_music_sonora_any_pc)
                    SettingsRow(
                        icon = Icons.Rounded.Computer,
                        title = stringResource(R.string.apple_music_sonora_preferred_pc),
                        value = selectedName,
                        onClick = {
                            val ids = listOf<String?>(null) + paired.map { it.id }
                            val nextIdx = (ids.indexOf(applePreferredPeerId) + 1) % ids.size
                            AppleMusicConfig.setPreferredPeerId(ids[nextIdx])
                        },
                    )
                }
                RowDivider()
                val statusText = when {
                    activeSpeakerPeer != null && activeTrackIsApple ->
                        stringResource(R.string.apple_music_sonora_status_playing_apple, activeSpeakerPeer.name)
                    activeSpeakerPeer != null ->
                        stringResource(R.string.apple_music_sonora_status_playing_pc, activeSpeakerPeer.name)
                    targetSonoraPeer != null ->
                        stringResource(R.string.apple_music_sonora_status_ready, targetSonoraPeer.name)
                    preferredPairedDevice != null ->
                        stringResource(R.string.apple_music_sonora_status_preferred_offline, preferredPairedDevice.name)
                    else ->
                        stringResource(R.string.apple_music_sonora_status_waiting)
                }
                SettingsRow(
                    icon = if (activeSpeakerPeer != null) Icons.Rounded.Computer else SfIcons.Phone,
                    title = statusText,
                    trailing = when {
                        activeSpeakerPeer != null -> {
                            {
                                TextButton(onClick = { LanConnect.leavePeer(resumeHere = true) }) {
                                    Text(stringResource(R.string.apple_music_sonora_play_on_phone))
                                }
                            }
                        }
                        targetSonoraPeer != null -> {
                            {
                                TextButton(onClick = { LanConnect.transferToPeer(targetSonoraPeer.id) }) {
                                    Text(stringResource(R.string.apple_music_sonora_play_on_pc))
                                }
                            }
                        }
                        else -> null
                    },
                )
            }
        }

        SettingsGroup(header = "QR & Direct Pairing") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                Text(
                    text = "Pair by PC QR Link",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Scan your desktop's QR code with the camera app to open Aria automatically, or paste its link below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PillTextField(
                        value = pairLink,
                        onValueChange = {
                            pairLink = it
                            if (pairStatus != null) pairStatus = null
                        },
                        placeholder = "bitchord-connect://pair?…",
                        enabled = !pairBusy,
                        container = MaterialTheme.colorScheme.surface,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { submitPairLink() }),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = submitPairLink,
                        enabled = !pairBusy && pairLink.isNotBlank(),
                    ) {
                        Text(if (pairBusy) "…" else "Connect")
                    }
                }
                pairStatus?.let { status ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (pairIsError) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }

            val endpoint = localEndpoint
            if (endpoint != null) {
                val (host, port) = endpoint
                val endpointText = "$host:$port"
                val phoneQrUri = remember(host, port, name) {
                    Uri.Builder()
                        .scheme("bitchord-connect")
                        .authority("phone")
                        .appendQueryParameter("host", host)
                        .appendQueryParameter("port", port.toString())
                        .appendQueryParameter("name", name)
                        .build()
                        .toString()
                }
                RowDivider()
                SettingsRow(
                    icon = SfIcons.ContentCopy,
                    title = "This phone's address",
                    subtitle = endpointText,
                    onClick = {
                        clipboard.setText(AnnotatedString(endpointText))
                        Toast.makeText(context, "Copied $endpointText", Toast.LENGTH_SHORT).show()
                    },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    QrCode(content = phoneQrUri, size = 112.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Direct address QR",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Enter $endpointText directly in Sonora if automatic discovery isn't available on this network.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // No PC app yet: where to get it.
        SettingsGroup {
            SettingsRow(
                icon = SfIcons.Download,
                title = stringResource(R.string.connect_download_pc),
                subtitle = stringResource(R.string.connect_download_pc_subtitle),
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, PC_APP_URL.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
            )
        }

        Text(
            text = stringResource(R.string.connect_footer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp),
        )
    }
}

/** Windows releases of the paired Sonora fork. */
private const val PC_APP_URL = "https://github.com/fiveclankers/sonora/releases/latest"

@Composable
private fun PairedRow(
    device: PairedDevice,
    addons: List<com.music.bitchord.connect.ConnectAddon>,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column {
    SettingsRow(
        icon = if (device.form == "desktop") Icons.Rounded.Computer else Icons.Rounded.Laptop,
        title = device.name,
        subtitle = subtitle,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (actionLabel != null && onAction != null) {
                    TextButton(onClick = onAction) {
                        Text(actionLabel)
                    }
                }
                TextButton(onClick = { LanConnect.forget(device.id) }) {
                    Text(stringResource(R.string.connect_forget))
                }
            }
        },
    )
    // The PC's addons, to add here: the same URLs work on both, and each
    // device gets its own token from the addon auth service.
    if (addons.isNotEmpty()) {
        Text(
            text = stringResource(R.string.connect_addons_on, device.name),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 56.dp, top = 2.dp),
        )
        addons.forEach { addon ->
            androidx.compose.foundation.layout.Row(
                modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 8.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text(
                    text = addon.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                if (LanConnect.hasAddon(addon.url)) {
                    Text(
                        stringResource(R.string.connect_addon_added_short),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                } else {
                    TextButton(onClick = { LanConnect.installAddon(addon) }) {
                        Text(stringResource(R.string.connect_addon_add))
                    }
                }
            }
        }
    }
    }
}
