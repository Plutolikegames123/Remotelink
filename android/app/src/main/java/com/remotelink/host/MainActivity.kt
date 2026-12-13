package com.remotelink.host

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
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
    private val auth = FirebaseAuth.getInstance()

    private var currentHostId: String? = null
    private var isOnline = false
    private var pendingSession: RemoteSessionDoc? = null
    private var heartbeatJob: Job? = null

    private val googleSignInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
        lifecycleScope.launch {
            runCatching {
                val account = task.getResult(ApiException::class.java)
                val idToken = account.idToken ?: error("Missing Google ID token")
                auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
            }.onSuccess {
                refreshSignedInState()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Sign-in failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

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
            // User declined Android's system screen-capture dialog -> reject session cleanly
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
        setupButtons()
        observeStates()
        refreshSignedInState()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionViews()
    }

    private fun setupButtons() {
        binding.btnSignIn.setOnClickListener {
            if (auth.currentUser == null) {
                val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestIdToken(getString(R.string.default_web_client_id))
                    .requestEmail()
                    .build()
                val client = GoogleSignIn.getClient(this, gso)
                googleSignInLauncher.launch(client.signInIntent)
            } else {
                setHostOnline(false)
                auth.signOut()
                refreshSignedInState()
            }
        }

        binding.btnCopyHostId.setOnClickListener {
            val id = currentHostId ?: return@setOnClickListener
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RemoteLink Host ID", hostIdManager.formatHostId(id)))
            Toast.makeText(this, "Host ID copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnToggleOnline.setOnClickListener {
            setHostOnline(!isOnline)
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

        binding.btnEnableAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnGrantNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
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

    private fun updatePermissionViews() {
        val accEnabled = RemoteControlAccessibilityService.isEnabled.value
        binding.txtAccessibilityState.text = if (accEnabled) {
            "Accessibility Control: Enabled"
        } else {
            "Accessibility Control: Disabled (Required for remote taps & swipes)"
        }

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

    private fun refreshSignedInState() {
        val user = auth.currentUser
        if (user == null) {
            binding.txtAccountStatus.text = "Not signed in"
            binding.btnSignIn.text = "Sign In"
            binding.txtHostId.text = "--- --- ---"
            binding.txtConnectionStatus.text = "Status: Sign in to register this device"
            binding.btnToggleOnline.isEnabled = false
            binding.btnCopyHostId.isEnabled = false
            return
        }

        binding.txtAccountStatus.text = user.displayName ?: user.email ?: "Signed In"
        binding.btnSignIn.text = "Sign Out"
        binding.txtConnectionStatus.text = "Status: Registering device..."

        lifecycleScope.launch {
            runCatching {
                hostIdManager.ensureRegisteredHost(
                    ownerUid = user.uid,
                    online = false,
                    sharingActive = ScreenCaptureService.isSharing.value,
                    accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                )
            }.onSuccess { hostId ->
                currentHostId = hostId
                binding.txtHostId.text = hostIdManager.formatHostId(hostId)
                binding.btnToggleOnline.isEnabled = true
                binding.btnCopyHostId.isEnabled = true
                binding.txtConnectionStatus.text = "Status: Offline (Tap Go Online when ready)"
            }.onFailure { err ->
                binding.txtConnectionStatus.text = "Status: Registration error (${err.message})"
            }
        }
    }

    private fun setHostOnline(enable: Boolean) {
        val user = auth.currentUser ?: return
        val hostId = currentHostId ?: return

        isOnline = enable
        binding.btnToggleOnline.text = if (enable) "Go Offline" else "Go Online & Accept Connections"
        binding.txtConnectionStatus.text = if (enable) {
            "Status: Online — Waiting for controller"
        } else {
            "Status: Offline"
        }

        lifecycleScope.launch {
            runCatching {
                hostIdManager.updateHeartbeat(
                    hostId = hostId,
                    online = enable,
                    sharingActive = ScreenCaptureService.isSharing.value,
                    accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                )
            }
        }

        heartbeatJob?.cancel()
        if (enable) {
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
                hostUid = user.uid,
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
        } else {
            signalingManager.stopAll()
            pendingSession = null
            binding.cardPendingRequest.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        if (!ScreenCaptureService.isSharing.value) {
            signalingManager.stopAll()
        }
        super.onDestroy()
    }
}
