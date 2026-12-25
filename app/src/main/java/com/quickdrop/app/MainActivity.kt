package com.quickdrop.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.IntentCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quickdrop.app.nfc.NfcReaderHelper
import com.quickdrop.app.ui.QuickDropTheme
import com.quickdrop.app.ui.QuickDropViewModel
import com.quickdrop.app.ui.ReceiveScreen
import com.quickdrop.app.ui.ReceiveStatus
import com.quickdrop.app.ui.SendScreen
import com.quickdrop.app.ui.SendStatus

class MainActivity : ComponentActivity() {

    private val viewModel: QuickDropViewModel by viewModels()
    private lateinit var nfcReaderHelper: NfcReaderHelper
    private val selectedTabState = mutableIntStateOf(0) // 0 = Gửi, 1 = Nhận

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        nfcReaderHelper = NfcReaderHelper(this)
        // Only consume a Share intent on a genuine fresh launch (not on recreate / relaunch from Recents)
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) {
            handleIncomingShareIntent(intent)
        }

        setContent {
            QuickDropTheme {
                QuickDropApp(
                    viewModel = viewModel,
                    nfcReaderHelper = nfcReaderHelper,
                    selectedTab = selectedTabState.intValue,
                    onSelectTab = { selectedTabState.intValue = it },
                    onVibrate = { triggerHapticFeedback() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = linkedSetOf<Uri>()

        when (intent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.let { uris.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.forEach { uris.add(it) }
            }
            else -> return
        }

        // Fallback: some gallery/file apps put URIs inside clipData
        if (uris.isEmpty()) {
            val clipData = intent.clipData
            if (clipData != null) {
                for (i in 0 until clipData.itemCount) {
                    clipData.getItemAt(i).uri?.let { uris.add(it) }
                }
            }
        }

        if (uris.isNotEmpty()) {
            selectedTabState.intValue = 0 // Switch directly to Send tab
            viewModel.onFilesSelected(uris.toList())
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.startNearbyDiscovery(
            onIncomingInvite = {
                triggerHapticFeedback()
                selectedTabState.intValue = 1 // Auto-switch to Receive confirmation card
            }
        )
    }

    override fun onPause() {
        super.onPause()
        nfcReaderHelper.stopAll()
        viewModel.pauseNearbyDiscovery()
    }

    private fun triggerHapticFeedback() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(50L)
            }
        }
    }
}

@Composable
private fun QuickDropApp(
    viewModel: QuickDropViewModel,
    nfcReaderHelper: NfcReaderHelper,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    onVibrate: () -> Unit
) {
    val sendState by viewModel.sendState.collectAsState()
    val receiveState by viewModel.receiveState.collectAsState()
    val deviceAlias by viewModel.deviceAlias.collectAsState()
    val nearbyPeers by viewModel.nearbyPeers.collectAsState()
    val invitingPeerId by viewModel.invitingPeerId.collectAsState()
    val inviteFeedback by viewModel.inviteFeedback.collectAsState()

    // Single-owner Smart NFC lifecycle:
    // - When NOT actively sending, enable NFC Reader on ANY tab (auto-re-enables on ON_RESUME).
    // - When actively sending (QR Ready/Sending), disable Reader so HCE card mode serves the payload.
    val isActivelySending = sendState.status is SendStatus.Ready || sendState.status is SendStatus.Sending
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, isActivelySending) {
        fun syncNfc() {
            if (!isActivelySending) {
                nfcReaderHelper.startReading { payload ->
                    onVibrate()
                    onSelectTab(1) // Auto-switch directly to Receive tab
                    viewModel.onPayloadDiscovered(payload, allowReplace = true)
                }
            } else {
                nfcReaderHelper.startSenderHceMode()
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> syncNfc()
                Lifecycle.Event.ON_PAUSE -> nfcReaderHelper.stopAll()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            syncNfc()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            nfcReaderHelper.stopAll()
        }
    }

    // Re-arm NFC Reader whenever Receive returns to Scanning (e.g., after Decline, Cancel,
    // Receive more, or remote /cancel) so NFC works again immediately without restarting the app.
    LaunchedEffect(receiveState.status, isActivelySending) {
        if (!isActivelySending &&
            receiveState.status is ReceiveStatus.Scanning &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            nfcReaderHelper.rearmReader { payload ->
                onVibrate()
                onSelectTab(1)
                viewModel.onPayloadDiscovered(payload, allowReplace = true)
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .statusBarsPadding()
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            // Minimalist wordmark + tappable fruit/food alias pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "DuckSend",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.5).sp
                    ),
                    color = MaterialTheme.colorScheme.onBackground
                )

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { viewModel.shuffleAlias() },
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Text(
                        text = deviceAlias,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Minimalist pill tab switcher
            MinimalSegmentedPill(
                options = listOf("Send", "Receive"),
                selectedIndex = selectedTab,
                onSelected = onSelectTab
            )

            Spacer(modifier = Modifier.height(22.dp))

            if (selectedTab == 0) {
                SendScreen(
                    state = sendState,
                    nearbyPeers = nearbyPeers,
                    invitingPeerId = invitingPeerId,
                    inviteFeedback = inviteFeedback,
                    isNfcEnabled = nfcReaderHelper.isNfcEnabled,
                    onFilesPicked = { viewModel.onFilesSelected(it) },
                    onModeChanged = { viewModel.setTransferMode(it) },
                    onInvitePeer = {
                        onVibrate()
                        viewModel.inviteNearbyPeer(it)
                    },
                    onRetry = { viewModel.startSendingSession() },
                    onReset = { viewModel.resetSend() }
                )
            } else {
                ReceiveScreen(
                    state = receiveState,
                    deviceAlias = deviceAlias,
                    isNfcSupported = nfcReaderHelper.isNfcSupported,
                    isNfcEnabled = nfcReaderHelper.isNfcEnabled,
                    onQrPayloadDetected = { payload ->
                        onVibrate()
                        viewModel.onPayloadDiscovered(payload)
                    },
                    onRetryPayload = { payload ->
                        viewModel.onPayloadDiscovered(payload, allowReplace = true)
                    },
                    onManualConnect = { addr, code ->
                        viewModel.connectManually(addr, code)
                    },
                    onAcceptTransfer = { viewModel.acceptIncomingTransfer() },
                    onDeclineOrReset = { viewModel.declineOrResetReceive() }
                )
            }
        }
    }
}

@Composable
private fun MinimalSegmentedPill(
    options: List<String>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val bgColor by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                label = "pillBg"
            )
            val textColor by animateColorAsState(
                targetValue = if (selected) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
                label = "pillText"
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .background(bgColor)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSelected(index) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = textColor
                )
            }
        }
    }
}
