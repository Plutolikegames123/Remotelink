package com.remotelink.host

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
    private var isOnline = false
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
        if (result.resultCode != Activity.RESULT_OK || result.data == null || session == null || hostId == null) {
            if (session != null) {
                lifecycleScope.launch {
                    runCatching {
                        signalingManager.rejectSession(session.sessionId, "Host declined system screen capture")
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

        hostIdManager = HostIdManager(applicationContext)
        binding.edtHostId.setText(hostIdManager.getSavedHostId())

        val prefs = getSharedPreferences("remotelink_host_prefs", Context.MODE_PRIVATE)
        binding.edtTurnUrl.setText(prefs.getString("turn_url", ""))
        binding.edtTurnUser.setText(prefs.getString("turn_user", ""))
        binding.edtTurnPass.setText(prefs.getString("turn_pass", ""))

        setupButtons()
        observeStates()
        initializeAnonymousAuth()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionViews()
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
                binding.txtConnectionStatus.text = "Status: Offline (Tap Go Online to accept connections)"
            }.onFailure { err ->
                binding.txtAccountStatus.text = "Firebase error: ${err.message}"
                binding.txtConnectionStatus.text =
                    "Enable Anonymous Sign-In in Firebase Console → Authentication → Sign-in method."
            }
        }
    }

    private fun setupButtons() {
        binding.btnRandomHostId.setOnClickListener {
            if (!isOnline) {
                val next = hostIdManager.generateThreeDigitId()
                binding.edtHostId.setText(next)
            }
        }

        binding.btnCopyHostId.setOnClickListener {
            val id = binding.edtHostId.text.toString().trim()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RemoteLink Host ID", id))
            Toast.makeText(this, "Host ID $id copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleOnline.setOnClickListener {
            toggleOnlineState(!isOnline)
        }

        binding.btnApprove.setOnClickListener {
            if (pendingSession == null) return@setOnClickListener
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

        binding.btnStopSharing.setOnClickListener {
            val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            startService(stopIntent)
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
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnSaveTurn.setOnClickListener {
            val prefs = getSharedPreferences("remotelink_host_prefs", Context.MODE_PRIVATE)
            prefs.edit()
                .putString("turn_url", binding.edtTurnUrl.text.toString().trim())
                .putString("turn_user", binding.edtTurnUser.text.toString().trim())
                .putString("turn_pass", binding.edtTurnPass.text.toString().trim())
                .apply()
            Toast.makeText(this, "TURN relay saved", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeStates() {
        lifecycleScope.launch {
            ScreenCaptureService.isSharing.collectLatest { sharing ->
                binding.cardActiveSharing.visibility = if (sharing) View.VISIBLE else View.GONE
                val ctrl = ScreenCaptureService.activeController.value ?: "Remote Controller"
                binding.txtActiveController.text = "$ctrl is currently viewing and controlling your screen."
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
            "Accessibility Control: Enabled (Remote taps & swipes ready)"
        } else {
            "Accessibility Control: Disabled (Required for remote taps & swipes)"
        }
        binding.layoutAccessibilitySteps.visibility = if (accEnabled) View.GONE else View.VISIBLE

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            binding.txtNotificationState.text = if (granted) {
                "Sharing Notification: Granted"
            } else {
                "Sharing Notification: Required on Android 13+"
            }
            binding.btnGrantNotifications.visibility = if (granted) View.GONE else View.VISIBLE
        } else {
            binding.txtNotificationState.text = "Sharing Notification: Granted"
            binding.btnGrantNotifications.visibility = View.GONE
        }
    }

    private fun toggleOnlineState(enable: Boolean) {
        val user = auth.currentUser
        if (user == null) {
            initializeAnonymousAuth()
            return
        }

        if (enable) {
            val desiredId = binding.edtHostId.text.toString().filter { it.isDigit() }
            if (desiredId.length != 3) {
                Toast.makeText(this, "Enter a 3-digit Host ID (e.g. 123)", Toast.LENGTH_SHORT).show()
                return
            }

            binding.btnToggleOnline.isEnabled = false
            binding.txtConnectionStatus.text = "Status: Registering ID $desiredId..."

            lifecycleScope.launch {
                runCatching {
                    hostIdManager.registerHostId(
                        desiredId = desiredId,
                        ownerUid = user.uid,
                        online = true,
                        sharingActive = ScreenCaptureService.isSharing.value,
                        accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                    )
                }.onSuccess { registeredId ->
                    currentHostId = registeredId
                    isOnline = true
                    binding.edtHostId.isEnabled = false
                    binding.btnRandomHostId.isEnabled = false
                    binding.btnToggleOnline.isEnabled = true
                    binding.btnToggleOnline.text = "Go Offline"
                    binding.txtConnectionStatus.text = "Status: Online as ID $registeredId — Waiting for controller"
                    startHeartbeatAndSignaling(user.uid, registeredId)
                }.onFailure { err ->
                    binding.btnToggleOnline.isEnabled = true
                    binding.txtConnectionStatus.text = "Status: ${err.message}"
                    Toast.makeText(this@MainActivity, err.message, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            isOnline = false
            heartbeatJob?.cancel()
            signalingManager.stopAll()
            pendingSession = null
            binding.cardPendingRequest.visibility = View.GONE
            binding.edtHostId.isEnabled = true
            binding.btnRandomHostId.isEnabled = true
            binding.btnToggleOnline.text = "Go Online & Accept Connections"
            binding.txtConnectionStatus.text = "Status: Offline"

            val hostId = currentHostId ?: return
            lifecycleScope.launch {
                runCatching {
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = false,
                        sharingActive = ScreenCaptureService.isSharing.value,
                        accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                    )
                }
            }
        }
    }

    private fun startHeartbeatAndSignaling(uid: String, hostId: String) {
        heartbeatJob?.cancel()
        heartbeatJob = lifecycleScope.launch {
            while (isActive && isOnline) {
                delay(45_000L)
                runCatching {
                    hostIdManager.updateHeartbeat(
                        hostId = hostId,
                        online = true,
                        sharingActive = ScreenCaptureService.isSharing.value,
                        accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                    )
                }
            }
        }

        signalingManager.listenForHostSessions(
            hostUid = uid,
            hostId = hostId,
            onSessionChanged = { session ->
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
                binding.txtConnectionStatus.text = "Status: Signaling error (${err.message})"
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
