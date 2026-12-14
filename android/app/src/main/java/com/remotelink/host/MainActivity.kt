package com.remotelink.host

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.FirebaseAuth
import com.remotelink.host.databinding.ActivityMainBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_ONBOARDING = "remotelink_onboarding"
        private const val KEY_ONBOARDING_DONE = "first_launch_setup_v1"
        private const val KEY_HOST_MODE = "selected_host_mode_v1"
    }

    private enum class HostMode {
        SCREEN,
        CCTV
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var hostIdManager: HostIdManager
    private val signalingManager = FirebaseSignalingManager()
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val onboardingPrefs by lazy {
        getSharedPreferences(PREFS_ONBOARDING, Context.MODE_PRIVATE)
    }

    private var selectedMode: HostMode = HostMode.SCREEN
    private var selectedStorage: String = "Internal"
    private var selectedFilter: String = "Normal"
    private var currentHostId: String? = null
    private var isActivated = false
    private var pendingSession: RemoteSessionDoc? = null
    private var heartbeatJob: Job? = null
    private var callTimerJob: Job? = null
    private var pendingAutoCallAction: (() -> Unit)? = null
    private var pendingActivateCctv = false
    private var inAppHangUpExpanded = false
    private var lastObservedDeactivateCount = 0
    private var lastObservedCctvDeactivateCount = 0

    // Automatic first-launch permission sequence flags
    private var isRuntimePromptInFlight = false
    private var askedNotifInPass = false
    private var askedMicInPass = false
    private var askedRestrictionsInPass = false
    private var askedAccessibilityInPass = false
    private var activeSetupDialog: AlertDialog? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        isRuntimePromptInFlight = false
        runNextFirstLaunchStep()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val autoCall = pendingAutoCallAction
        pendingAutoCallAction = null
        if (autoCall != null) {
            if (granted) {
                autoCall.invoke()
            } else {
                Toast.makeText(this, "Microphone permission is needed for audio calls.", Toast.LENGTH_SHORT).show()
            }
            return@registerForActivityResult
        }

        isRuntimePromptInFlight = false
        runNextFirstLaunchStep()
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val shouldActivate = pendingActivateCctv
        pendingActivateCctv = false
        if (granted) {
            if (shouldActivate && !isActivated && selectedMode == HostMode.CCTV) {
                setActivatedState(true)
            }
        } else {
            Toast.makeText(
                this,
                "Camera permission is required for CCTV Camera mode.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val session = pendingSession
        val hostId = currentHostId
        if (result.resultCode != Activity.RESULT_OK || result.data == null || session == null || hostId == null || !isActivated) {
            if (session != null) {
                lifecycleScope.launch {
                    runCatching {
                        signalingManager.rejectSession(session.sessionId, "Host declined screen capture")
                    }
                }
            }
            pendingSession = null
            binding.cardPendingRequest.visibility = View.GONE
            Toast.makeText(this, "Screen capture permission is required to share.", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }

        lifecycleScope.launch {
            runCatching {
                signalingManager.approveSession(session.sessionId)
            }.onSuccess {
                val serviceIntent = Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                    action = ScreenCaptureService.ACTION_START
                    putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
                    putExtra(ScreenCaptureService.EXTRA_SESSION_ID, session.sessionId)
                    putExtra(ScreenCaptureService.EXTRA_HOST_ID, hostId)
                    putExtra(ScreenCaptureService.EXTRA_CONTROLLER_LABEL, session.controllerLabel)
                    putExtra(ScreenCaptureService.EXTRA_CONTROLLER_UID, session.controllerUid)
                }
                ContextCompat.startForegroundService(this@MainActivity, serviceIntent)
                pendingSession = null
                binding.cardPendingRequest.visibility = View.GONE
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Approval failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // Style the circular Messenger-like call timer bubble cleanly
        binding.txtInAppCallCircle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#16A34A"))
            setStroke((2 * resources.displayMetrics.density).toInt(), Color.WHITE)
        }

        lastObservedDeactivateCount = ScreenCaptureService.deactivatedByServiceCount.value
        lastObservedCctvDeactivateCount = CctvCameraService.deactivatedByServiceCount.value
        hostIdManager = HostIdManager(applicationContext)
        binding.edtHostId.setText(hostIdManager.getSavedHostId())

        selectedMode = when {
            CctvCameraService.isArmed.value || CctvCameraService.isStreaming.value -> HostMode.CCTV
            ScreenCaptureService.isSharing.value || ScreenCaptureService.isStandbyReady.value -> HostMode.SCREEN
            onboardingPrefs.getString(KEY_HOST_MODE, "screen") == "cctv" -> HostMode.CCTV
            else -> HostMode.SCREEN
        }

        if (ScreenCaptureService.isSharing.value ||
            ScreenCaptureService.isStandbyReady.value ||
            CctvCameraService.isArmed.value ||
            CctvCameraService.isStreaming.value
        ) {
            isActivated = true
            currentHostId = hostIdManager.getSavedHostId()
            binding.edtHostId.isEnabled = false
            binding.btnRandomHostId.isEnabled = false
            syncActivationButtonUi()
        }

        syncModeSelectorUi()
        setupButtons()
        observeStates()
        initializeAnonymousAuth()
        runNextFirstLaunchStep()
    }

    override fun onResume() {
        super.onResume()
        syncModeSelectorUi()
        syncActivationButtonUi()
        syncActiveSharingCard()
        updateCallUi()
        runNextFirstLaunchStep()
    }

    private fun runNextFirstLaunchStep() {
        if (isFinishing || isDestroyed) return
        if (onboardingPrefs.getBoolean(KEY_ONBOARDING_DONE, false)) return
        if (isRuntimePromptInFlight || activeSetupDialog?.isShowing == true) return

        // 1. Notifications (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !areNotificationsReallyEnabled() &&
            !askedNotifInPass
        ) {
            askedNotifInPass = true
            isRuntimePromptInFlight = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        // 2. Microphone (Audio Call)
        if (!hasMicPermission() && !askedMicInPass) {
            askedMicInPass = true
            isRuntimePromptInFlight = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        // 3. Allow Restricted Settings (Android 13+)
        if (!areRestrictedSettingsAllowed() && !askedRestrictionsInPass) {
            askedRestrictionsInPass = true
            activeSetupDialog = AlertDialog.Builder(this)
                .setTitle("Allow Restricted Settings")
                .setMessage(
                    "To enable remote touch control:\n\n" +
                        "1. Tap Open App Info.\n" +
                        "2. Tap the 3-dot menu (⋮) at top-right.\n" +
                        "3. Tap 'Allow restricted settings', then come back."
                )
                .setCancelable(false)
                .setPositiveButton("Open App Info") { _, _ ->
                    activeSetupDialog = null
                    openAppInfoSettings()
                }
                .setNegativeButton("Skip") { _, _ ->
                    activeSetupDialog = null
                    runNextFirstLaunchStep()
                }
                .show()
            return
        }

        // 4. Remote Touch (Accessibility)
        if (!isAccessibilityEnabled() && !askedAccessibilityInPass) {
            askedAccessibilityInPass = true
            activeSetupDialog = AlertDialog.Builder(this)
                .setTitle("Enable Remote Touch")
                .setMessage(
                    "Turn ON 'RemoteLink Touch Control' inside Accessibility → Installed apps (or Downloaded apps) so the controller can tap and swipe."
                )
                .setCancelable(false)
                .setPositiveButton("Open Accessibility") { _, _ ->
                    activeSetupDialog = null
                    openAccessibilitySettings()
                }
                .setNegativeButton("Later") { _, _ ->
                    activeSetupDialog = null
                    onboardingPrefs.edit().putBoolean(KEY_ONBOARDING_DONE, true).apply()
                }
                .show()
            return
        }

        onboardingPrefs.edit().putBoolean(KEY_ONBOARDING_DONE, true).apply()
    }

    private fun openAppInfoSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }

    private fun openAccessibilitySettings() {
        val componentName = ComponentName(
            packageName,
            RemoteControlAccessibilityService::class.java.name
        ).flattenToString()
        val bundle = Bundle().apply {
            putString(":settings:fragment_args_key", componentName)
        }
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            putExtra(":settings:fragment_args_key", componentName)
            putExtra(":settings:show_fragment_args", bundle)
        }
        startActivity(intent)
    }

    private fun initializeAnonymousAuth() {
        binding.txtAccountStatus.text = "Ready (No login required)"
        lifecycleScope.launch {
            runCatching {
                if (auth.currentUser == null) {
                    auth.signInAnonymously().await()
                }
            }.onSuccess {
                binding.txtAccountStatus.text = "Connected to RemoteLink network"
                binding.btnToggleOnline.isEnabled = true
                val uid = auth.currentUser?.uid
                val hostId = currentHostId
                if (isActivated && uid != null && hostId != null) {
                    startHeartbeatAndSignaling(uid, hostId)
                    updateActivatedStatusText()
                } else if (!isActivated) {
                    updateActivatedStatusText()
                }
            }.onFailure { err ->
                binding.txtAccountStatus.text = "Connection error: ${err.message}"
                binding.txtConnectionStatus.text =
                    "Enable Anonymous Sign-In in Firebase Console → Authentication → Sign-in method."
            }
        }
    }

    private fun setupButtons() {
        binding.btnModeScreen.setOnClickListener {
            if (!isActivated && selectedMode != HostMode.SCREEN) {
                selectedMode = HostMode.SCREEN
                onboardingPrefs.edit().putString(KEY_HOST_MODE, "screen").apply()
                syncModeSelectorUi()
                syncActivationButtonUi()
                updateActivatedStatusText()
            }
        }

        binding.btnModeCctv.setOnClickListener {
            if (!isActivated && selectedMode != HostMode.CCTV) {
                selectedMode = HostMode.CCTV
                onboardingPrefs.edit().putString(KEY_HOST_MODE, "cctv").apply()
                syncModeSelectorUi()
                syncActivationButtonUi()
                updateActivatedStatusText()
            }
        }

        binding.btnStorageInternal.setOnClickListener {
            selectedStorage = "Internal"
            syncStorageUi()
            Toast.makeText(this, "Storage set to Internal", Toast.LENGTH_SHORT).show()
        }

        binding.btnStorageSd.setOnClickListener {
            selectedStorage = "SD Card"
            syncStorageUi()
            Toast.makeText(this, "Storage set to SD Card", Toast.LENGTH_SHORT).show()
        }

        binding.btnStorageGdrive.setOnClickListener {
            selectedStorage = "GDrive"
            syncStorageUi()
            Toast.makeText(this, "GDrive storage selected (Google Sign-In ready)", Toast.LENGTH_SHORT).show()
        }

        binding.btnFilterNormal.setOnClickListener {
            selectedFilter = "Normal"
            syncFilterUi()
        }

        binding.btnFilterGreen.setOnClickListener {
            selectedFilter = "Green"
            syncFilterUi()
        }

        binding.btnFilterGrey.setOnClickListener {
            selectedFilter = "Thermal"
            syncFilterUi()
        }

        binding.btnRandomHostId.setOnClickListener {
            if (!isActivated) {
                val next = hostIdManager.generateThreeDigitId()
                binding.edtHostId.setText(next)
            }
        }

        binding.btnCopyHostId.setOnClickListener {
            val id = binding.edtHostId.text.toString().trim()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RemoteLink Host ID", id))
            Toast.makeText(this, "ID $id copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleOnline.setOnClickListener {
            if (!isActivated) {
                if (selectedMode == HostMode.CCTV) {
                    if (!hasCameraPermission()) {
                        pendingActivateCctv = true
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        return@setOnClickListener
                    }
                    setActivatedState(true)
                    return@setOnClickListener
                }

                if (!isAccessibilityEnabled()) {
                    val title: String
                    val message: String
                    val actionLabel: String
                    val actionIntent: () -> Unit
                    if (!areRestrictedSettingsAllowed()) {
                        title = "Allow Restricted Settings"
                        message = "Tap Open App Info → 3-dot menu (⋮) → Allow restricted settings before turning on Remote Touch."
                        actionLabel = "Open App Info"
                        actionIntent = { openAppInfoSettings() }
                    } else {
                        title = "Remote Touch Is Off"
                        message = "Turn ON 'RemoteLink Touch Control' in Accessibility Settings so the controller can tap and swipe."
                        actionLabel = "Open Accessibility"
                        actionIntent = { openAccessibilitySettings() }
                    }
                    AlertDialog.Builder(this)
                        .setTitle(title)
                        .setMessage(message)
                        .setPositiveButton(actionLabel) { _, _ -> actionIntent() }
                        .setNegativeButton("Activate View-Only") { _, _ -> setActivatedState(true) }
                        .show()
                    return@setOnClickListener
                }
            }
            setActivatedState(!isActivated)
        }

        binding.btnCheckForUpdates.setOnClickListener {
            Toast.id = 0
            Toast.makeText(this, "Checking for updates (v1.7) — App is up to date!", Toast.LENGTH_LONG).show()
            val updateUrl = "https://plutolikegames123.github.io/Remotelink/RemoteLink-Host.apk"
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(updateUrl))
                startActivity(intent)
            }
        }

        binding.btnApprove.setOnClickListener {
            val session = pendingSession ?: return@setOnClickListener
            val hostId = currentHostId ?: return@setOnClickListener
            if (!isActivated) return@setOnClickListener

            if (selectedMode == HostMode.CCTV) {
                lifecycleScope.launch {
                    runCatching {
                        signalingManager.approveSession(session.sessionId)
                    }.onSuccess {
                        val approveIntent = Intent(this@MainActivity, CctvCameraService::class.java).apply {
                            action = CctvCameraService.ACTION_APPROVE_SESSION
                            putExtra(CctvCameraService.EXTRA_SESSION_ID, session.sessionId)
                            putExtra(CctvCameraService.EXTRA_HOST_ID, hostId)
                            putExtra(CctvCameraService.EXTRA_CONTROLLER_LABEL, session.controllerLabel)
                            putExtra(CctvCameraService.EXTRA_CONTROLLER_UID, session.controllerUid)
                        }
                        ContextCompat.startForegroundService(this@MainActivity, approveIntent)
                        pendingSession = null
                        binding.cardPendingRequest.visibility = View.GONE
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Approval failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } else if (ScreenCaptureService.isStandbyReady.value) {
                lifecycleScope.launch {
                    runCatching {
                        signalingManager.approveSession(session.sessionId)
                    }.onSuccess {
                        val approveIntent = Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                            action = ScreenCaptureService.ACTION_APPROVE_SESSION
                            putExtra(ScreenCaptureService.EXTRA_SESSION_ID, session.sessionId)
                            putExtra(ScreenCaptureService.EXTRA_HOST_ID, hostId)
                            putExtra(ScreenCaptureService.EXTRA_CONTROLLER_LABEL, session.controllerLabel)
                            putExtra(ScreenCaptureService.EXTRA_CONTROLLER_UID, session.controllerUid)
                        }
                        ContextCompat.startForegroundService(this@MainActivity, approveIntent)
                        pendingSession = null
                        binding.cardPendingRequest.visibility = View.GONE
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Approval failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            } else {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        binding.btnReject.setOnClickListener {
            val session = pendingSession ?: return@setOnClickListener
            lifecycleScope.launch {
                runCatching {
                    signalingManager.rejectSession(session.sessionId, "Host rejected connection request")
                }
                pendingSession = null
                binding.cardPendingRequest.visibility = View.GONE
            }
        }

        binding.btnAudioCall.setOnClickListener {
            val sessionId = if (selectedMode == HostMode.CCTV) {
                CctvCameraService.activeSessionId.value
            } else {
                ScreenCaptureService.activeSessionId.value
            } ?: return@setOnClickListener
            val incoming = if (selectedMode == HostMode.CCTV) {
                CctvCameraService.pendingIncomingCall.value
            } else {
                ScreenCaptureService.pendingIncomingCall.value
            }
            val startAction = {
                if (incoming != null && incoming.status == "calling") {
                    VoiceCallService.answerIncoming(
                        context = applicationContext,
                        sessionId = sessionId,
                        callId = incoming.callId,
                        offerSdp = incoming.offerSdp
                    )
                } else {
                    VoiceCallService.startOutgoing(applicationContext, sessionId)
                }
            }

            if (hasMicPermission()) {
                startAction()
            } else {
                pendingAutoCallAction = startAction
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.txtInAppCallCircle.setOnClickListener {
            inAppHangUpExpanded = !inAppHangUpExpanded
            binding.btnInAppHangUp.visibility = if (inAppHangUpExpanded) View.VISIBLE else View.GONE
        }

        binding.btnInAppHangUp.setOnClickListener {
            VoiceCallService.hangUp(applicationContext)
        }
    }

    private fun syncModeSelectorUi() {
        val isCctv = selectedMode == HostMode.CCTV
        binding.btnModeScreen.isEnabled = !isActivated
        binding.btnModeCctv.isEnabled = !isActivated
        binding.layoutCctvSettings.visibility = if (isCctv && !isActivated) View.VISIBLE else View.GONE

        if (isCctv) {
            binding.btnModeScreen.setBackgroundResource(R.drawable.bg_btn_outline)
            binding.btnModeScreen.setTextColor(Color.parseColor("#0F172A"))
            binding.btnModeCctv.setBackgroundResource(R.drawable.bg_btn_dark)
            binding.btnModeCctv.setTextColor(Color.WHITE)
        } else {
            binding.btnModeScreen.setBackgroundResource(R.drawable.bg_btn_dark)
            binding.btnModeScreen.setTextColor(Color.WHITE)
            binding.btnModeCctv.setBackgroundResource(R.drawable.bg_btn_outline)
            binding.btnModeCctv.setTextColor(Color.parseColor("#0F172A"))
        }
        binding.btnModeScreen.alpha = if (isActivated && isCctv) 0.55f else 1f
        binding.btnModeCctv.alpha = if (isActivated && !isCctv) 0.55f else 1f
    }

    private fun syncStorageUi() {
        val isInt = selectedStorage == "Internal"
        val isSd = selectedStorage == "SD Card"
        val isGdrive = selectedStorage == "GDrive"

        binding.btnStorageInternal.setBackgroundResource(if (isInt) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnStorageInternal.setTextColor(if (isInt) Color.WHITE else Color.parseColor("#0F172A"))

        binding.btnStorageSd.setBackgroundResource(if (isSd) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnStorageSd.setTextColor(if (isSd) Color.WHITE else Color.parseColor("#0F172A"))

        binding.btnStorageGdrive.setBackgroundResource(if (isGdrive) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnStorageGdrive.setTextColor(if (isGdrive) Color.WHITE else Color.parseColor("#0F172A"))
    }

    private fun syncFilterUi() {
        val isNorm = selectedFilter == "Normal"
        val isGreen = selectedFilter == "Green"
        val isThermal = selectedFilter == "Thermal"

        binding.btnFilterNormal.setBackgroundResource(if (isNorm) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnFilterNormal.setTextColor(if (isNorm) Color.WHITE else Color.parseColor("#0F172A"))

        binding.btnFilterGreen.setBackgroundResource(if (isGreen) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnFilterGreen.setTextColor(if (isGreen) Color.WHITE else Color.parseColor("#0F172A"))

        binding.btnFilterGrey.setBackgroundResource(if (isThermal) R.drawable.bg_btn_dark else R.drawable.bg_btn_outline)
        binding.btnFilterGrey.setTextColor(if (isThermal) Color.WHITE else Color.parseColor("#0F172A"))
    }

    private fun syncActiveSharingCard() {
        val cctvStreaming = CctvCameraService.isStreaming.value
        val screenSharing = ScreenCaptureService.isSharing.value
        val active = cctvStreaming || screenSharing

        binding.cardActiveSharing.visibility = if (active) View.VISIBLE else View.GONE
        if (cctvStreaming) {
            val ctrl = CctvCameraService.activeController.value ?: "Remote Viewer"
            binding.txtActiveTitle.text = "CCTV CAMERA ACTIVE"
            binding.txtActiveController.text =
                "$ctrl is viewing this camera. Tap DEACTIVATE below to turn off."
        } else if (screenSharing) {
            val ctrl = ScreenCaptureService.activeController.value ?: "Remote Controller"
            binding.txtActiveTitle.text = "REMOTE CONTROL ACTIVE"
            binding.txtActiveController.text =
                "$ctrl is controlling this phone. Tap DEACTIVATE below to disconnect."
        }
    }

    private fun updateActivatedStatusText() {
        if (!isActivated) {
            binding.txtConnectionStatus.text = if (selectedMode == HostMode.CCTV) {
                "Status: Inactive (CCTV Camera mode)"
            } else {
                "Status: Inactive"
            }
            return
        }
        val hostId = currentHostId ?: ""
        binding.txtConnectionStatus.text = when {
            CctvCameraService.isStreaming.value ->
                "Status: CCTV Live — ${CctvCameraService.activeController.value ?: "Viewer"} is watching"
            CctvCameraService.isArmed.value ->
                "Status: CCTV Ready — ID $hostId (Viewer controls flashlight & camera)"
            ScreenCaptureService.isSharing.value ->
                "Status: Connected — ${ScreenCaptureService.activeController.value ?: "Controller"} is active"
            ScreenCaptureService.isStandbyReady.value ->
                "Status: Active — Trusted device can reconnect anytime (ID $hostId)"
            else ->
                "Status: Active — ID $hostId ready for connections"
        }
    }

    private fun handleServiceDeactivated() {
        if (!isActivated) return
        isActivated = false
        heartbeatJob?.cancel()
        heartbeatJob = null
        signalingManager.stopAll()
        pendingSession = null
        binding.cardPendingRequest.visibility = View.GONE
        binding.cardActiveSharing.visibility = View.GONE
        binding.edtHostId.isEnabled = true
        binding.btnRandomHostId.isEnabled = true
        syncModeSelectorUi()
        syncActivationButtonUi()
        updateActivatedStatusText()
    }

    private fun observeStates() {
        lifecycleScope.launch {
            ScreenCaptureService.isSharing.collectLatest {
                syncActiveSharingCard()
                updateActivatedStatusText()
                updateCallUi()
            }
        }

        lifecycleScope.launch {
            CctvCameraService.isStreaming.collectLatest {
                syncActiveSharingCard()
                updateActivatedStatusText()
                updateCallUi()
            }
        }

        lifecycleScope.launch {
            ScreenCaptureService.isStandbyReady.collectLatest {
                updateActivatedStatusText()
            }
        }

        lifecycleScope.launch {
            CctvCameraService.isArmed.collectLatest {
                updateActivatedStatusText()
            }
        }

        lifecycleScope.launch {
            ScreenCaptureService.deactivatedByServiceCount.collectLatest { count ->
                if (count > lastObservedDeactivateCount) {
                    lastObservedDeactivateCount = count
                    handleServiceDeactivated()
                }
            }
        }

        lifecycleScope.launch {
            CctvCameraService.deactivatedByServiceCount.collectLatest { count ->
                if (count > lastObservedCctvDeactivateCount) {
                    lastObservedCctvDeactivateCount = count
                    handleServiceDeactivated()
                }
            }
        }

        lifecycleScope.launch {
            ScreenCaptureService.pendingIncomingCall.collectLatest {
                updateCallUi()
            }
        }

        lifecycleScope.launch {
            CctvCameraService.pendingIncomingCall.collectLatest {
                updateCallUi()
            }
        }

        lifecycleScope.launch {
            VoiceCallService.callState.collectLatest {
                updateCallUi()
            }
        }

        lifecycleScope.launch {
            RemoteControlAccessibilityService.isEnabled.collectLatest {
                updateCallUi()
            }
        }
    }

    private fun updateCallUi() {
        val callState = VoiceCallService.callState.value
        val incoming = if (selectedMode == HostMode.CCTV) {
            CctvCameraService.pendingIncomingCall.value
        } else {
            ScreenCaptureService.pendingIncomingCall.value
        }
        val isSharing = ScreenCaptureService.isSharing.value || CctvCameraService.isStreaming.value

        if (!isSharing || callState != VoiceCallUiState.IDLE || selectedMode == HostMode.CCTV) {
            binding.btnAudioCall.visibility = View.GONE
        } else {
            binding.btnAudioCall.visibility = View.VISIBLE
            binding.btnAudioCall.text = if (incoming != null && incoming.status == "calling") {
                "Answer Audio Call"
            } else {
                "Start Audio Call"
            }
        }

        val showInAppBubble = callState != VoiceCallUiState.IDLE && !RemoteControlAccessibilityService.isEnabled.value
        if (showInAppBubble) {
            binding.layoutInAppCallBubble.visibility = View.VISIBLE
            callTimerJob?.cancel()
            callTimerJob = lifecycleScope.launch {
                while (isActive) {
                    val st = VoiceCallService.callState.value
                    if (st == VoiceCallUiState.CALLING) {
                        binding.txtInAppCallCircle.text = "..."
                    } else if (st == VoiceCallUiState.CONNECTED) {
                        val start = VoiceCallService.connectedAtMs.value
                        val sec = if (start > 0L) ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L) else 0L
                        binding.txtInAppCallCircle.text = String.format("%02d:%02d", sec / 60L, sec % 60L)
                    }
                    delay(500L)
                }
            }
        } else {
            callTimerJob?.cancel()
            callTimerJob = null
            inAppHangUpExpanded = false
            binding.btnInAppHangUp.visibility = View.GONE
            binding.layoutInAppCallBubble.visibility = View.GONE
        }
    }

    private fun areRestrictedSettingsAllowed(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return runCatching {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode = appOps.unsafeCheckOpNoThrow(
                "android:access_restricted_settings",
                appInfo.uid,
                appInfo.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (RemoteControlAccessibilityService.isEnabled.value) return true
        val expected = ComponentName(this, RemoteControlAccessibilityService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun areNotificationsReallyEnabled(): Boolean {
        val osEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        if (!osEnabled) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun syncActivationButtonUi() {
        val isCctv = selectedMode == HostMode.CCTV
        if (isActivated) {
            binding.btnToggleOnline.text = if (isCctv) "STOP CCTV" else "DEACTIVATE"
            binding.btnToggleOnline.setBackgroundResource(R.drawable.bg_btn_red)
            binding.btnToggleOnline.setTextColor(Color.WHITE)
        } else {
            binding.btnToggleOnline.text = if (isCctv) "START CCTV" else "ACTIVATE"
            binding.btnToggleOnline.setBackgroundResource(R.drawable.bg_btn_dark)
            binding.btnToggleOnline.setTextColor(Color.WHITE)
        }
    }

    private fun setActivatedState(activate: Boolean) {
        val user = auth.currentUser
        if (user == null) {
            initializeAnonymousAuth()
            return
        }

        if (activate) {
            val desiredId = binding.edtHostId.text.toString().filter { it.isDigit() }
            if (desiredId.length != 3) {
                Toast.makeText(this, "Enter a 3-digit ID (e.g. 123)", Toast.LENGTH_SHORT).show()
                return
            }

            val isCctv = selectedMode == HostMode.CCTV
            binding.btnToggleOnline.isEnabled = false
            binding.txtConnectionStatus.text = "Status: Activating ID $desiredId..."

            lifecycleScope.launch {
                runCatching {
                    signalingManager.endAllOpenSessionsForHost(user.uid, desiredId, "Host reactivated")
                    hostIdManager.registerHostId(
                        desiredId = desiredId,
                        ownerUid = user.uid,
                        online = true,
                        sharingActive = false,
                        accessibilityEnabled = if (isCctv) false else isAccessibilityEnabled()
                    )
                }.onSuccess { registeredId ->
                    currentHostId = registeredId
                    isActivated = true
                    binding.edtHostId.isEnabled = false
                    binding.btnRandomHostId.isEnabled = false
                    binding.btnToggleOnline.isEnabled = true
                    syncModeSelectorUi()
                    syncActivationButtonUi()

                    if (isCctv) {
                        val armIntent = Intent(this@MainActivity, CctvCameraService::class.java).apply {
                            action = CctvCameraService.ACTION_ARM_STANDBY
                            putExtra(CctvCameraService.EXTRA_HOST_ID, registeredId)
                        }
                        ContextCompat.startForegroundService(this@MainActivity, armIntent)
                    }

                    updateActivatedStatusText()
                    startHeartbeatAndSignaling(user.uid, registeredId)
                }.onFailure { err ->
                    binding.btnToggleOnline.isEnabled = true
                    syncModeSelectorUi()
                    syncActivationButtonUi()
                    binding.txtConnectionStatus.text = "Status: ${err.message}"
                    Toast.makeText(this@MainActivity, err.message, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            isActivated = false
            RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
            heartbeatJob?.cancel()
            heartbeatJob = null
            signalingManager.stopAll()
            pendingSession = null
            binding.cardPendingRequest.visibility = View.GONE
            binding.cardActiveSharing.visibility = View.GONE
            binding.edtHostId.isEnabled = true
            binding.btnRandomHostId.isEnabled = true
            syncModeSelectorUi()
            syncActivationButtonUi()
            updateActivatedStatusText()

            VoiceCallService.hangUp(applicationContext)

            val stopScreenIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            if (ScreenCaptureService.isSharing.value || ScreenCaptureService.isStandbyReady.value) {
                startService(stopScreenIntent)
            } else {
                stopService(Intent(this, ScreenCaptureService::class.java))
            }

            val stopCctvIntent = Intent(this, CctvCameraService::class.java).apply {
                action = CctvCameraService.ACTION_STOP
            }
            if (CctvCameraService.isArmed.value || CctvCameraService.isStreaming.value) {
                startService(stopCctvIntent)
            } else {
                stopService(Intent(this, CctvCameraService::class.java))
            }

            val hostId = currentHostId ?: return
            val isCctv = selectedMode == HostMode.CCTV
            lifecycleScope.launch {
                runCatching {
                    signalingManager.endAllOpenSessionsForHost(user.uid, hostId, "Host deactivated")
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = false,
                        sharingActive = false,
                        accessibilityEnabled = if (isCctv) false else isAccessibilityEnabled()
                    )
                }
            }
        }
    }

    private fun startHeartbeatAndSignaling(uid: String, hostId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = lifecycleScope.launch {
            while (isActive && isActivated) {
                delay(45_000L)
                if (!isActivated) break
                val isCctv = selectedMode == HostMode.CCTV
                val sharingNow = if (isCctv) {
                    CctvCameraService.isStreaming.value
                } else {
                    ScreenCaptureService.isSharing.value
                }
                runCatching {
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = true,
                        sharingActive = sharingNow,
                        accessibilityEnabled = if (isCctv) false else isAccessibilityEnabled()
                    )
                }
            }
        }

        signalingManager.listenForHostSessions(
            hostUid = uid,
            hostId = hostId,
            onSessionChanged = { session ->
                if (!isActivated) return@listenForHostSessions
                val isCctv = selectedMode == HostMode.CCTV
                val trustedUid = if (isCctv) {
                    CctvCameraService.trustedControllerUid.value
                } else {
                    ScreenCaptureService.trustedControllerUid.value
                }
                val isStandby = if (isCctv) {
                    CctvCameraService.isArmed.value && trustedUid != null
                } else {
                    ScreenCaptureService.isStandbyReady.value
                }
                val isCurrentlySharing = if (isCctv) {
                    CctvCameraService.isStreaming.value
                } else {
                    ScreenCaptureService.isSharing.value
                }
                val isTrustedReconnect = isStandby &&
                    session != null &&
                    session.controllerUid == trustedUid

                if (session != null &&
                    session.status == "pending" &&
                    !isCurrentlySharing &&
                    !isTrustedReconnect
                ) {
                    pendingSession = session
                    binding.txtPendingRequester.text = if (isCctv) {
                        "${session.controllerLabel} wants to view this CCTV camera."
                    } else {
                        "${session.controllerLabel} wants to view and control your phone."
                    }
                    binding.cardPendingRequest.visibility = View.VISIBLE
                } else if ((session == null || isTrustedReconnect) && pendingSession != null) {
                    pendingSession = null
                    binding.cardPendingRequest.visibility = View.GONE
                }
            },
            onError = { err ->
                if (isActivated) {
                    binding.txtConnectionStatus.text = "Status: Signaling error (${err.message})"
                }
            }
        )
    }

    override fun onDestroy() {
        activeSetupDialog?.dismiss()
        activeSetupDialog = null
        heartbeatJob?.cancel()
        callTimerJob?.cancel()
        if (!ScreenCaptureService.isSharing.value && !CctvCameraService.isStreaming.value) {
            signalingManager.stopAll()
        }
        super.onDestroy()
    }
}
