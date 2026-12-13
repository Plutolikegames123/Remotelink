package com.remotelink.host

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var hostIdManager: HostIdManager
    private val signalingManager = FirebaseSignalingManager()
    private val auth by lazy { FirebaseAuth.getInstance() }

    private var currentHostId: String? = null
    private var isActivated = false
    private var pendingSession: RemoteSessionDoc? = null
    private var heartbeatJob: Job? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        updatePermissionViews()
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

        // Ensure content fits cleanly inside system bars and notches on Android 15+ and all screen sizes
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        hostIdManager = HostIdManager(applicationContext)
        binding.edtHostId.setText(hostIdManager.getSavedHostId())

        if (ScreenCaptureService.isSharing.value) {
            isActivated = true
            currentHostId = hostIdManager.getSavedHostId()
            binding.edtHostId.isEnabled = false
            binding.btnRandomHostId.isEnabled = false
            syncActivationButtonUi()
        }

        setupButtons()
        observeStates()
        initializeAnonymousAuth()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionViews()
        syncActivationButtonUi()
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
                if (!isActivated) {
                    binding.txtConnectionStatus.text = "Status: Inactive (Tap ACTIVATE to allow connections)"
                }
            }.onFailure { err ->
                binding.txtAccountStatus.text = "Connection error: ${err.message}"
                binding.txtConnectionStatus.text =
                    "Enable Anonymous Sign-In in Firebase Console → Authentication → Sign-in method."
            }
        }
    }

    private fun setupButtons() {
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
            setActivatedState(!isActivated)
        }

        binding.btnApprove.setOnClickListener {
            if (pendingSession == null || !isActivated) return@setOnClickListener
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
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

        binding.btnAllowRestricted.setOnClickListener {
            val appInfoIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(appInfoIntent)
        }

        binding.btnEnableAccessibility.setOnClickListener {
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

        binding.btnGrantNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    return@setOnClickListener
                }
            }
            val notifIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(notifIntent)
        }
    }

    private fun observeStates() {
        lifecycleScope.launch {
            ScreenCaptureService.isSharing.collectLatest { sharing ->
                binding.cardActiveSharing.visibility = if (sharing) View.VISIBLE else View.GONE
                val ctrl = ScreenCaptureService.activeController.value ?: "Remote Controller"
                binding.txtActiveController.text = "$ctrl is controlling this phone. Tap DEACTIVATE below to disconnect."
                if (!sharing && isActivated && currentHostId != null) {
                    binding.txtConnectionStatus.text = "Status: Active — ID ${currentHostId} ready for connections"
                }
            }
        }

        lifecycleScope.launch {
            RemoteControlAccessibilityService.isEnabled.collectLatest {
                updatePermissionViews()
            }
        }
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

    private fun updatePermissionViews() {
        val accEnabled = isAccessibilityEnabled()
        binding.txtAccessibilityState.text = if (accEnabled) {
            "Remote Touch: Enabled"
        } else {
            "Remote Touch: Disabled"
        }
        binding.layoutAccessibilitySteps.visibility = if (accEnabled) View.GONE else View.VISIBLE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            binding.txtNotificationState.text = if (granted) {
                "Notification: Granted"
            } else {
                "Notification: Required (Tap Notification below)"
            }
            binding.btnGrantNotifications.text = if (granted) "Notification Settings" else "Notification"
        } else {
            binding.txtNotificationState.text = "Notification: Granted"
            binding.btnGrantNotifications.text = "Notification Settings"
        }
    }

    private fun syncActivationButtonUi() {
        if (isActivated) {
            binding.btnToggleOnline.text = "DEACTIVATE"
            binding.btnToggleOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
            binding.btnToggleOnline.setTextColor(Color.WHITE)
        } else {
            binding.btnToggleOnline.text = "ACTIVATE"
            binding.btnToggleOnline.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#0F172A"))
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

            binding.btnToggleOnline.isEnabled = false
            binding.txtConnectionStatus.text = "Status: Activating ID $desiredId..."

            lifecycleScope.launch {
                runCatching {
                    // Clean up any leftover open sessions from earlier runs so reconnect always works
                    signalingManager.endAllOpenSessionsForHost(user.uid, desiredId, "Host reactivated")
                    hostIdManager.registerHostId(
                        desiredId = desiredId,
                        ownerUid = user.uid,
                        online = true,
                        sharingActive = false,
                        accessibilityEnabled = isAccessibilityEnabled()
                    )
                }.onSuccess { registeredId ->
                    currentHostId = registeredId
                    isActivated = true
                    binding.edtHostId.isEnabled = false
                    binding.btnRandomHostId.isEnabled = false
                    binding.btnToggleOnline.isEnabled = true
                    syncActivationButtonUi()
                    binding.txtConnectionStatus.text = "Status: Active — ID $registeredId ready for connections"
                    startHeartbeatAndSignaling(user.uid, registeredId)
                }.onFailure { err ->
                    binding.btnToggleOnline.isEnabled = true
                    syncActivationButtonUi()
                    binding.txtConnectionStatus.text = "Status: ${err.message}"
                    Toast.makeText(this@MainActivity, err.message, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            // Immediately revoke touch control & stop screen capture service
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
            syncActivationButtonUi()
            binding.txtConnectionStatus.text = "Status: Inactive"

            // Stop ScreenCaptureService cleanly if running
            val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            if (ScreenCaptureService.isSharing.value) {
                startService(stopIntent)
            } else {
                stopService(Intent(this, ScreenCaptureService::class.java))
            }

            val hostId = currentHostId ?: return
            lifecycleScope.launch {
                runCatching {
                    signalingManager.endAllOpenSessionsForHost(user.uid, hostId, "Host deactivated")
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = false,
                        sharingActive = false,
                        accessibilityEnabled = isAccessibilityEnabled()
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
                runCatching {
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = true,
                        sharingActive = ScreenCaptureService.isSharing.value,
                        accessibilityEnabled = isAccessibilityEnabled()
                    )
                }
            }
        }

        signalingManager.listenForHostSessions(
            hostUid = uid,
            hostId = hostId,
            onSessionChanged = { session ->
                if (!isActivated) return@listenForHostSessions
                if (session != null && session.status == "pending" && !ScreenCaptureService.isSharing.value) {
                    pendingSession = session
                    binding.txtPendingRequester.text =
                        "${session.controllerLabel} wants to view and control your phone."
                    binding.cardPendingRequest.visibility = View.VISIBLE
                } else if (session == null && pendingSession != null) {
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
        heartbeatJob?.cancel()
        if (!ScreenCaptureService.isSharing.value) {
            signalingManager.stopAll()
        }
        super.onDestroy()
    }
}
