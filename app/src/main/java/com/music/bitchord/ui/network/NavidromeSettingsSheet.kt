package com.music.bitchord.ui.network

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.navidrome.MobileStreamPolicy
import com.music.bitchord.data.navidrome.NavidromeConfig
import com.music.bitchord.data.navidrome.NavidromeIndex
import com.music.bitchord.data.navidrome.NavidromeProbe
import com.music.bitchord.data.navidrome.ProbeSnapshot
import com.music.bitchord.data.navidrome.ProbeState
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.PAGE_GUTTER
import com.music.bitchord.ui.components.PillSegmentedControl
import com.music.bitchord.ui.components.PillTextField
import com.music.bitchord.ui.components.continuous
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale

private val NavidromeSyncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

// 0 disables the mobile size cap (NavidromeConfig.setLargeFileThresholdMb clamps to 0..2048).
private const val THRESHOLD_OFF_MB = 0
private val THRESHOLD_OPTIONS_MB = listOf(40, 60, 100, THRESHOLD_OFF_MB)
private val THRESHOLD_LABELS = listOf("40 MB", "60 MB", "100 MB", "Off")
private val POLICY_OPTIONS = listOf(
    MobileStreamPolicy.SMART_OPUS_256,
    MobileStreamPolicy.ALWAYS_RAW_FLAC,
    MobileStreamPolicy.ALWAYS_OPUS_256,
)
private val POLICY_LABELS = listOf("Smart Opus", "Raw FLAC", "Always Opus")

/**
 * Modal frosted-style configuration sheet for the Navidrome server, mobile
 * transcoding policy, YouTube fallback routing, and cached index status.
 *
 * Uses [ModalBottomSheet] in its own window so it works identically whether
 * opened from [NetworkScreen] or hoisted into `MainActivity.kt` (avoiding the
 * Haze self-sampling trap inside `hazeSource` root tabs).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavidromeSettingsSheet(
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val storedUrl by NavidromeConfig.serverUrl.collectAsStateWithLifecycle()
    val storedUsername by NavidromeConfig.username.collectAsStateWithLifecycle()
    val enabled by NavidromeConfig.enabled.collectAsStateWithLifecycle()
    val preferOwnedOnYouTube by NavidromeConfig.preferOwnedOnYouTube.collectAsStateWithLifecycle()
    val serverForwardsLastFm by NavidromeConfig.serverForwardsLastFm.collectAsStateWithLifecycle()
    val serverForwardsListenBrainz by NavidromeConfig.serverForwardsListenBrainz.collectAsStateWithLifecycle()
    val mobileStreamPolicy by NavidromeConfig.mobileStreamPolicy.collectAsStateWithLifecycle()
    val largeFileThresholdMb by NavidromeConfig.largeFileThresholdMb.collectAsStateWithLifecycle()

    val probe by NavidromeProbe.status.collectAsStateWithLifecycle()
    val tracks by NavidromeIndex.tracks.collectAsStateWithLifecycle()
    val playlists by NavidromeIndex.playlists.collectAsStateWithLifecycle()
    val syncing by NavidromeIndex.syncing.collectAsStateWithLifecycle()
    val lastSyncedMs by NavidromeIndex.lastSyncedMs.collectAsStateWithLifecycle()
    val lastError by NavidromeIndex.lastError.collectAsStateWithLifecycle()

    // Seed drafts once on open so external store refreshes never clobber typing.
    var urlInput by remember { mutableStateOf(storedUrl) }
    var usernameInput by remember { mutableStateOf(storedUsername) }
    var passwordInput by remember { mutableStateOf(NavidromeConfig.currentPassword()) }
    var passwordVisible by remember { mutableStateOf(false) }

    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ProbeSnapshot?>(null) }
    var confirmingDisconnect by remember { mutableStateOf(false) }

    val configured = NavidromeConfig.isConfigured() || storedUrl.isNotBlank()
    val canSubmit = urlInput.isNotBlank() && usernameInput.isNotBlank() && passwordInput.isNotEmpty()
    val fieldFill = MaterialTheme.colorScheme.surface
    val cardShape = RoundedCornerShape(14.dp).continuous()
    val onlineColor = statusOnlineColor()
    val offlineColor = statusOfflineColor()

    val runTest: () -> Unit = runTest@{
        if (!canSubmit || testing) return@runTest
        testing = true
        testResult = null
        val targetUrl = urlInput.trim()
        val targetUser = usernameInput.trim()
        val targetPassword = passwordInput
        scope.launch {
            testResult = NavidromeProbe.testCredentials(targetUrl, targetUser, targetPassword)
            testing = false
        }
    }

    val saveAndSync: () -> Unit = saveAndSync@{
        if (!canSubmit || testing) return@saveAndSync
        val nextUrl = NavidromeConfig.normalizeUrl(urlInput)
        val nextUsername = usernameInput.trim()
        val prevUrl = NavidromeConfig.normalizeUrl(storedUrl)
        val prevUsername = storedUsername.trim()
        if (nextUrl != prevUrl || nextUsername != prevUsername) {
            NavidromeIndex.clearCache()
        }
        NavidromeConfig.saveCredentials(
            url = nextUrl,
            username = nextUsername,
            password = passwordInput,
            enabled = true,
        )
        NavidromeSyncScope.launch {
            NavidromeProbe.checkNow(force = true)
            NavidromeIndex.syncNow()
        }
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.statusBarsPadding(),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp).continuous(),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .size(width = 38.dp, height = 4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PAGE_GUTTER)
                .padding(bottom = 24.dp),
        ) {
            // Sheet Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Navidrome Server",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(4.dp))
                    val (dotColor, summary) = statusPillLabel(configured, enabled, probe)
                    Text(
                        text = if (configured) NavidromeProbe.formatSummary(probe).ifBlank { summary } else summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = when {
                            configured && enabled && probe.state == ProbeState.ONLINE -> dotColor
                            configured && enabled && probe.state == ProbeState.OFFLINE -> offlineColor
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = SfIcons.Close,
                        contentDescription = "Close",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Connection Section
            SectionLabel("CONNECTION")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FieldLabel("Server URL")
                PillTextField(
                    value = urlInput,
                    onValueChange = {
                        urlInput = it
                        testResult = null
                    },
                    placeholder = "https://music.afenterprises.in",
                    enabled = !testing,
                    container = fieldFill,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Next,
                    ),
                )

                FieldLabel("Username")
                PillTextField(
                    value = usernameInput,
                    onValueChange = {
                        usernameInput = it
                        testResult = null
                    },
                    placeholder = "Username",
                    enabled = !testing,
                    container = fieldFill,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )

                FieldLabel("Password")
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(fieldFill),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PillTextField(
                        value = passwordInput,
                        onValueChange = {
                            passwordInput = it
                            testResult = null
                        },
                        placeholder = "Password",
                        enabled = !testing,
                        isPassword = !passwordVisible,
                        container = Color.Transparent,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { saveAndSync() }),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { passwordVisible = !passwordVisible },
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = if (passwordVisible) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = if (passwordVisible) "Hide password" else "Show password",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                // Inline Test Connection result
                testResult?.let { result ->
                    val ok = result.state == ProbeState.ONLINE
                    val color = if (ok) onlineColor else MaterialTheme.colorScheme.error
                    val message = if (ok) {
                        val ms = result.latencyMs?.let { " · $it ms" }.orEmpty()
                        "Connected$ms"
                    } else {
                        result.error?.takeIf { it.isNotBlank() } ?: "Could not reach server"
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(color.copy(alpha = 0.14f))
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(color),
                        )
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.W600),
                            color = color,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val buttonShape = RoundedCornerShape(12.dp)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(buttonShape)
                            .background(MaterialTheme.colorScheme.surface)
                            .border(
                                0.5.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.8f),
                                buttonShape,
                            )
                            .alpha(if (canSubmit && !testing) 1f else 0.45f)
                            .clickable(enabled = canSubmit && !testing, onClick = runTest),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (testing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            Text(
                                text = "Test Connection",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.W600,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(buttonShape)
                            .background(
                                MaterialTheme.colorScheme.primary.copy(
                                    alpha = if (canSubmit && !testing) 1f else 0.35f,
                                ),
                            )
                            .clickable(enabled = canSubmit && !testing, onClick = saveAndSync),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Save & Sync",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.W600,
                            ),
                            color = MaterialTheme.colorScheme.onPrimary,
                            maxLines = 1,
                        )
                    }
                }

                if (configured) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                    )
                    if (!confirmingDisconnect) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .alpha(if (!testing) 1f else 0.45f)
                                .clickable(enabled = !testing) { confirmingDisconnect = true }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Disconnect",
                                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.W600),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable { confirmingDisconnect = false },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Keep Server",
                                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp),
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.error.copy(alpha = if (!testing) 1f else 0.45f))
                                    .clickable(enabled = !testing) {
                                        NavidromeConfig.clearCredentials()
                                        NavidromeIndex.clearCache()
                                        urlInput = ""
                                        usernameInput = ""
                                        passwordInput = ""
                                        testResult = null
                                        confirmingDisconnect = false
                                        onDismiss()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "Confirm Disconnect",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.W600,
                                    ),
                                    color = MaterialTheme.colorScheme.onError,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(22.dp))

            // Playback & Redundancy Section
            SectionLabel("PLAYBACK & REDUNDANCY")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { NavidromeConfig.setPreferOwnedOnYouTube(!preferOwnedOnYouTube) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Prefer My Server on YouTube Tabs",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Matches songs against your local Navidrome index instantly and falls back to YouTube automatically when your server is offline.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IosSwitch(
                        checked = preferOwnedOnYouTube,
                        onCheckedChange = NavidromeConfig::setPreferOwnedOnYouTube,
                    )
                }

                SheetRule()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = configured) { NavidromeConfig.setEnabled(!enabled) }
                        .alpha(if (configured) 1f else 0.45f)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Enable Navidrome Server",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Temporarily pause server requests without disconnecting.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IosSwitch(
                        checked = enabled,
                        onCheckedChange = NavidromeConfig::setEnabled,
                        enabled = configured,
                    )
                }

                SheetRule()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = configured) {
                            NavidromeConfig.setServerForwardsLastFm(!serverForwardsLastFm)
                        }
                        .alpha(if (configured) 1f else 0.45f)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Navidrome forwards to Last.fm",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Skip direct Last.fm scrobbles on Navidrome streams. Falls back to direct scrobbling if Navidrome is offline or rejects scrobble.view; Aria cannot confirm downstream delivery after Navidrome accepts a listen.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IosSwitch(
                        checked = serverForwardsLastFm,
                        onCheckedChange = NavidromeConfig::setServerForwardsLastFm,
                        enabled = configured,
                    )
                }

                SheetRule()

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = configured) {
                            NavidromeConfig.setServerForwardsListenBrainz(!serverForwardsListenBrainz)
                        }
                        .alpha(if (configured) 1f else 0.45f)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Navidrome forwards to ListenBrainz",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Skip direct ListenBrainz scrobbles on Navidrome streams. Falls back to direct scrobbling if Navidrome is offline or rejects scrobble.view; Aria cannot confirm downstream delivery after Navidrome accepts a listen.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    IosSwitch(
                        checked = serverForwardsListenBrainz,
                        onCheckedChange = NavidromeConfig::setServerForwardsListenBrainz,
                        enabled = configured,
                    )
                }

                SheetRule()

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Mobile Data Streaming",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    PillSegmentedControl(
                        options = POLICY_LABELS,
                        selectedIndex = POLICY_OPTIONS.indexOf(mobileStreamPolicy),
                        onSelect = { NavidromeConfig.setMobileStreamPolicy(POLICY_OPTIONS[it]) },
                    )
                    Text(
                        text = when (mobileStreamPolicy) {
                            MobileStreamPolicy.SMART_OPUS_256 ->
                                "Smart (Wi-Fi FLAC, Mobile Opus): Raw FLAC on Wi-Fi, Opus 256k on mobile data."
                            MobileStreamPolicy.ALWAYS_RAW_FLAC ->
                                "Raw FLAC (with mobile cap): Raw FLAC on Wi-Fi; on mobile data, raw FLAC unless the file exceeds the threshold below, then Opus 256k."
                            MobileStreamPolicy.ALWAYS_OPUS_256 ->
                                "Always Opus 256k (Wi-Fi & Mobile): Transcodes to Opus 256k on both Wi-Fi and mobile data."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                SheetRule()

                val usesMobileThreshold = mobileStreamPolicy == MobileStreamPolicy.ALWAYS_RAW_FLAC
                val selectedThresholdIndex = THRESHOLD_OPTIONS_MB.indexOf(largeFileThresholdMb)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (usesMobileThreshold) 1f else 0.5f)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Large-file mobile transcode threshold",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (selectedThresholdIndex == -1) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (largeFileThresholdMb <= THRESHOLD_OFF_MB) "Off" else "$largeFileThresholdMb MB",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    PillSegmentedControl(
                        options = THRESHOLD_LABELS,
                        selectedIndex = selectedThresholdIndex,
                        onSelect = { NavidromeConfig.setLargeFileThresholdMb(THRESHOLD_OPTIONS_MB[it]) },
                        enabled = usesMobileThreshold,
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            // Status Footer Card
            SectionLabel("LIBRARY CACHE")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), cardShape)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    CacheStat(label = "Songs", value = tracks.size.toString(), modifier = Modifier.weight(1f))
                    CacheStat(label = "Playlists", value = playlists.size.toString(), modifier = Modifier.weight(1f))
                    CacheStat(
                        label = "Last Sync",
                        value = formatRelativeSyncTime(lastSyncedMs),
                        modifier = Modifier.weight(1.2f),
                    )
                }

                lastError?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                        .alpha(if (configured && !syncing) 1f else 0.45f)
                        .clickable(enabled = configured && !syncing) {
                            NavidromeSyncScope.launch {
                                NavidromeProbe.checkNow(force = true)
                                NavidromeIndex.syncNow()
                            }
                        },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (syncing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Syncing…",
                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    } else {
                        Icon(
                            imageVector = SfIcons.Cached,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Sync Now",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.W600,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(Locale.ROOT),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, bottom = 8.dp),
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 2.dp),
    )
}

@Composable
private fun SheetRule() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f),
    )
}

@Composable
private fun CacheStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}
