package com.remotelink.host

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.remotelink.host.ACTION_START_SHARING"
        const val ACTION_STOP = "com.remotelink.host.ACTION_STOP_SHARING"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_HOST_ID = "extra_host_id"
        const val EXTRA_CONTROLLER_LABEL = "extra_controller_label"

        private const val CHANNEL_ID = "remotelink_sharing_channel"
        private const val NOTIFICATION_ID = 4102

        private val _isSharing = MutableStateFlow(false)
        val isSharing: StateFlow<Boolean> = _isSharing

        private val _activeController = MutableStateFlow<String?>(null)
        val activeController: StateFlow<String?> = _activeController

        private val _activeSessionId = MutableStateFlow<String?>(null)
        val activeSessionId: StateFlow<String?> = _activeSessionId

        private val _pendingIncomingCall = MutableStateFlow<VoiceCallDoc?>(null)
        val pendingIncomingCall: StateFlow<VoiceCallDoc?> = _pendingIncomingCall
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signalingManager = FirebaseSignalingManager()
    private val voiceWatchManager = FirebaseSignalingManager()
    private var webRtcManager: WebRtcHostManager? = null
    private var hostIdManager: HostIdManager? = null

    private var currentSessionId: String? = null
    private var currentHostId: String? = null
    private var lastAppliedAnswer: String = ""
    private var handledCallId: String = ""

    @Volatile
    private var isStopping = false

    override fun onCreate() {
        super.onCreate()
        hostIdManager = HostIdManager(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharingAndCleanup("Host deactivated")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
                val hostId = intent.getStringExtra(EXTRA_HOST_ID) ?: ""
                val controllerLabel = intent.getStringExtra(EXTRA_CONTROLLER_LABEL) ?: "Remote Controller"

                if (resultData == null || sessionId.isEmpty() || hostId.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                isStopping = false
                signalingManager.stopAll()
                voiceWatchManager.stopAll()
                webRtcManager?.stop()
                webRtcManager = null

                startForegroundNotification(controllerLabel)
                beginStreamingSession(sessionId, hostId, controllerLabel, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification(controllerLabel: String) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RemoteLink Active")
            .setContentText("$controllerLabel is viewing & controlling this phone")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Deactivate", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun beginStreamingSession(
        sessionId: String,
        hostId: String,
        controllerLabel: String,
        mediaProjectionResultData: Intent
    ) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: run {
            stopSharingAndCleanup("Host unauthenticated")
            return
        }

        currentSessionId = sessionId
        currentHostId = hostId
        lastAppliedAnswer = ""
        handledCallId = ""
        _isSharing.value = true
        _activeController.value = controllerLabel
        _activeSessionId.value = sessionId
        _pendingIncomingCall.value = null
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = true

        val rtc = WebRtcHostManager(
            context = applicationContext,
            onOfferCreated = { sdp, resolution ->
                if (isStopping) return@WebRtcHostManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.publishOffer(sessionId, sdp, resolution)
                    }
                }
            },
            onLocalIceCandidate = { cand ->
                if (isStopping) return@WebRtcHostManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.addHostIceCandidate(
                            sessionId = sessionId,
                            hostUid = uid,
                            candidate = cand.sdp,
                            sdpMid = cand.sdpMid ?: "0",
                            sdpMLineIndex = cand.sdpMLineIndex
                        )
                    }
                }
            },
            onIceStateChanged = { state ->
                if (state == PeerConnection.IceConnectionState.CLOSED ||
                    state == PeerConnection.IceConnectionState.FAILED
                ) {
                    serviceScope.launch {
                        stopSharingAndCleanup("WebRTC connection closed")
                    }
                }
            },
            onProjectionRevoked = {
                serviceScope.launch {
                    stopSharingAndCleanup("Screen sharing stopped")
                }
            }
        )
        webRtcManager = rtc

        serviceScope.launch {
            runCatching {
                hostIdManager?.updateSharingStatus(
                    hostId = hostId,
                    sharingActive = true,
                    accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                )
                rtc.startSession(mediaProjectionResultData)
            }.onFailure {
                stopSharingAndCleanup("Failed to start screen capture")
            }
        }

        signalingManager.listenForControllerIce(sessionId) { cand ->
            if (!isStopping) {
                webRtcManager?.addRemoteIceCandidate(cand)
            }
        }

        signalingManager.listenToSingleSession(
            sessionId = sessionId,
            onSessionChanged = { session ->
                if (session == null) {
                    stopSharingAndCleanup("Session ended")
                    return@listenToSingleSession
                }
                if (session.answerType == "answer" &&
                    session.answerSdp.isNotEmpty() &&
                    session.answerSdp != lastAppliedAnswer
                ) {
                    lastAppliedAnswer = session.answerSdp
                    webRtcManager?.applyRemoteAnswer(session.answerSdp)
                }
            },
            onError = {
                stopSharingAndCleanup("Signaling connection lost")
            }
        )

        // Listen for incoming 1-tap audio calls from the controller during this session
        voiceWatchManager.listenToVoiceCall(sessionId) { voiceDoc ->
            if (isStopping) return@listenToVoiceCall
            if (voiceDoc == null || voiceDoc.status == "ended") {
                _pendingIncomingCall.value = null
                return@listenToVoiceCall
            }
            if (voiceDoc.status == "calling" &&
                voiceDoc.callerRole == "controller" &&
                voiceDoc.offerSdp.isNotEmpty() &&
                voiceDoc.callId != handledCallId &&
                VoiceCallService.callState.value == VoiceCallUiState.IDLE
            ) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    handledCallId = voiceDoc.callId
                    _pendingIncomingCall.value = null
                    VoiceCallService.answerIncoming(
                        context = applicationContext,
                        sessionId = sessionId,
                        callId = voiceDoc.callId,
                        offerSdp = voiceDoc.offerSdp
                    )
                } else {
                    _pendingIncomingCall.value = voiceDoc
                }
            }
        }
    }

    private fun stopSharingAndCleanup(reason: String) {
        if (isStopping) return
        isStopping = true

        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _activeController.value = null
        _activeSessionId.value = null
        _pendingIncomingCall.value = null

        VoiceCallService.hangUp(applicationContext)

        val sessionId = currentSessionId
        val hostId = currentHostId
        currentSessionId = null

        signalingManager.stopAll()
        voiceWatchManager.stopAll()
        webRtcManager?.stop()
        webRtcManager = null

        serviceScope.launch {
            try {
                withTimeoutOrNull(2500L) {
                    if (!sessionId.isNullOrEmpty()) {
                        runCatching { signalingManager.endSession(sessionId, reason) }
                    }
                    if (!hostId.isNullOrEmpty()) {
                        runCatching {
                            hostIdManager?.updateSharingStatus(
                                hostId = hostId,
                                sharingActive = false,
                                accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                            )
                        }
                    }
                }
            } finally {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "RemoteLink Screen Sharing",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Visible indicator whenever your screen is being shared or controlled."
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isStopping = true
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _activeController.value = null
        _activeSessionId.value = null
        _pendingIncomingCall.value = null
        VoiceCallService.hangUp(applicationContext)
        signalingManager.stopAll()
        voiceWatchManager.stopAll()
        webRtcManager?.stop()
        webRtcManager = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
