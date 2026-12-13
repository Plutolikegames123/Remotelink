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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.PeerConnection

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.remotelink.host.ACTION_START_SHARING"
        const val ACTION_APPROVE_SESSION = "com.remotelink.host.ACTION_APPROVE_SESSION"
        const val ACTION_STOP = "com.remotelink.host.ACTION_STOP_SHARING"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_HOST_ID = "extra_host_id"
        const val EXTRA_CONTROLLER_LABEL = "extra_controller_label"
        const val EXTRA_CONTROLLER_UID = "extra_controller_uid"

        private const val CHANNEL_ID = "remotelink_sharing_channel"
        private const val NOTIFICATION_ID = 4102

        private val _isSharing = MutableStateFlow(false)
        val isSharing: StateFlow<Boolean> = _isSharing

        private val _isStandbyReady = MutableStateFlow(false)
        val isStandbyReady: StateFlow<Boolean> = _isStandbyReady

        private val _trustedControllerUid = MutableStateFlow<String?>(null)
        val trustedControllerUid: StateFlow<String?> = _trustedControllerUid

        private val _activeController = MutableStateFlow<String?>(null)
        val activeController: StateFlow<String?> = _activeController

        private val _activeSessionId = MutableStateFlow<String?>(null)
        val activeSessionId: StateFlow<String?> = _activeSessionId

        private val _pendingIncomingCall = MutableStateFlow<VoiceCallDoc?>(null)
        val pendingIncomingCall: StateFlow<VoiceCallDoc?> = _pendingIncomingCall

        private val _deactivatedByServiceCount = MutableStateFlow(0)
        val deactivatedByServiceCount: StateFlow<Int> = _deactivatedByServiceCount
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signalingManager = FirebaseSignalingManager()
    private val voiceWatchManager = FirebaseSignalingManager()
    private val standbySignalingManager = FirebaseSignalingManager()

    private var webRtcManager: WebRtcHostManager? = null
    private var hostIdManager: HostIdManager? = null
    private var standbyHeartbeatJob: Job? = null

    private var currentSessionId: String? = null
    private var currentHostId: String? = null
    private var lastAppliedAnswer: String = ""
    private var handledCallId: String = ""
    private var autoReconnectingSessionId: String? = null

    @Volatile
    private var isStoppingAll = false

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
                val controllerUid = intent.getStringExtra(EXTRA_CONTROLLER_UID) ?: ""

                if (resultData == null || sessionId.isEmpty() || hostId.isEmpty() || controllerUid.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                isStoppingAll = false
                currentHostId = hostId
                _trustedControllerUid.value = controllerUid
                _isStandbyReady.value = true

                startForegroundNotification("$controllerLabel is viewing & controlling this phone")
                startServiceHeartbeat(hostId)
                startStandbyTrustedListener(hostId)
                beginStreamingSession(sessionId, hostId, controllerLabel, resultData)
            }
            ACTION_APPROVE_SESSION -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
                val hostId = intent.getStringExtra(EXTRA_HOST_ID) ?: currentHostId ?: ""
                val controllerLabel = intent.getStringExtra(EXTRA_CONTROLLER_LABEL) ?: "Remote Controller"
                val controllerUid = intent.getStringExtra(EXTRA_CONTROLLER_UID) ?: ""

                if (sessionId.isEmpty() || hostId.isEmpty() || controllerUid.isEmpty() || webRtcManager?.hasActiveCapture() != true) {
                    return START_NOT_STICKY
                }

                isStoppingAll = false
                currentHostId = hostId
                _trustedControllerUid.value = controllerUid
                _isStandbyReady.value = true

                updateNotification("$controllerLabel is viewing & controlling this phone")
                beginStreamingSession(sessionId, hostId, controllerLabel, null)
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String): Notification {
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RemoteLink Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Deactivate", stopIntent)
            .build()
    }

    private fun startForegroundNotification(text: String) {
        val notification = buildNotification(text)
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

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun ensureWebRtcManager(): WebRtcHostManager {
        webRtcManager?.let { return it }

        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: ""
        val created = WebRtcHostManager(
            context = applicationContext,
            onOfferCreated = { connectionToken, sdp, resolution ->
                if (isStoppingAll || currentSessionId != connectionToken) return@WebRtcHostManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.publishOffer(connectionToken, sdp, resolution)
                    }
                }
            },
            onLocalIceCandidate = { connectionToken, cand ->
                if (isStoppingAll || currentSessionId != connectionToken || uid.isEmpty()) return@WebRtcHostManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.addHostIceCandidate(
                            sessionId = connectionToken,
                            hostUid = uid,
                            candidate = cand.sdp,
                            sdpMid = cand.sdpMid ?: "0",
                            sdpMLineIndex = cand.sdpMLineIndex
                        )
                    }
                }
            },
            onIceStateChanged = { connectionToken, state ->
                if (isStoppingAll || currentSessionId != connectionToken) return@WebRtcHostManager
                if (state == PeerConnection.IceConnectionState.CLOSED ||
                    state == PeerConnection.IceConnectionState.FAILED
                ) {
                    serviceScope.launch {
                        enterStandbyMode("Connection dropped — ready for reconnect")
                    }
                }
            },
            onProjectionRevoked = {
                serviceScope.launch {
                    stopSharingAndCleanup("Screen sharing stopped")
                }
            }
        )
        webRtcManager = created
        return created
    }

    private fun beginStreamingSession(
        sessionId: String,
        hostId: String,
        controllerLabel: String,
        mediaProjectionResultData: Intent?
    ) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: run {
            stopSharingAndCleanup("Host unauthenticated")
            return
        }

        signalingManager.stopAll()
        voiceWatchManager.stopAll()

        currentSessionId = sessionId
        currentHostId = hostId
        lastAppliedAnswer = ""
        handledCallId = ""
        _isSharing.value = true
        _isStandbyReady.value = true
        _activeController.value = controllerLabel
        _activeSessionId.value = sessionId
        _pendingIncomingCall.value = null
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = true

        updateNotification("$controllerLabel is viewing & controlling this phone")

        val rtc = ensureWebRtcManager()

        serviceScope.launch {
            runCatching {
                hostIdManager?.updateSharingStatus(
                    hostId = hostId,
                    sharingActive = true,
                    accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                )
                rtc.startSession(sessionId, mediaProjectionResultData)
            }.onFailure {
                if (rtc.hasActiveCapture()) {
                    enterStandbyMode("Stream interrupted — ready for reconnect")
                } else {
                    stopSharingAndCleanup("Failed to start screen capture")
                }
            }
        }

        signalingManager.listenForControllerIce(sessionId) { cand ->
            if (!isStoppingAll && currentSessionId == sessionId) {
                webRtcManager?.addRemoteIceCandidate(cand)
            }
        }

        signalingManager.listenToSingleSession(
            sessionId = sessionId,
            onSessionChanged = { session ->
                if (isStoppingAll || currentSessionId != sessionId) return@listenToSingleSession
                if (session == null) {
                    enterStandbyMode("Session ended — ready for reconnect")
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
                if (!isStoppingAll && currentSessionId == sessionId) {
                    enterStandbyMode("Signaling interrupted — ready for reconnect")
                }
            }
        )

        // Listen for incoming 1-tap audio calls from the controller during this session
        voiceWatchManager.listenToVoiceCall(sessionId) { voiceDoc ->
            if (isStoppingAll || currentSessionId != sessionId) return@listenToVoiceCall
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

    private fun startStandbyTrustedListener(hostId: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        standbySignalingManager.stopAll()
        standbySignalingManager.listenForHostSessions(
            hostUid = uid,
            hostId = hostId,
            onSessionChanged = { session ->
                if (isStoppingAll || !_isStandbyReady.value) return@listenForHostSessions
                val trustedUid = _trustedControllerUid.value ?: return@listenForHostSessions
                if (session != null &&
                    session.status == "pending" &&
                    !_isSharing.value &&
                    currentSessionId == null &&
                    session.controllerUid == trustedUid &&
                    autoReconnectingSessionId != session.sessionId &&
                    webRtcManager?.hasActiveCapture() == true
                ) {
                    autoReconnectingSessionId = session.sessionId
                    serviceScope.launch {
                        runCatching {
                            signalingManager.approveSession(session.sessionId)
                        }.onSuccess {
                            if (!isStoppingAll && _isStandbyReady.value && currentSessionId == null) {
                                beginStreamingSession(
                                    sessionId = session.sessionId,
                                    hostId = hostId,
                                    controllerLabel = session.controllerLabel,
                                    mediaProjectionResultData = null
                                )
                            }
                        }.onFailure {
                            autoReconnectingSessionId = null
                        }
                    }
                }
            },
            onError = {
                // Standby listener stays armed; temporary offline errors recover on reconnect
            }
        )
    }

    private fun startServiceHeartbeat(hostId: String) {
        standbyHeartbeatJob?.cancel()
        standbyHeartbeatJob = serviceScope.launch {
            while (isActive && !isStoppingAll && _isStandbyReady.value) {
                delay(45_000L)
                if (isStoppingAll || !_isStandbyReady.value) break
                runCatching {
                    hostIdManager?.updateHeartbeat(
                        hostId = hostId,
                        online = true,
                        sharingActive = _isSharing.value,
                        accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                    )
                }
            }
        }
    }

    private fun enterStandbyMode(reason: String) {
        if (isStoppingAll) return
        val endedSessionId = currentSessionId
        val hostId = currentHostId

        if (endedSessionId == null && !_isSharing.value) return

        currentSessionId = null
        autoReconnectingSessionId = null
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _activeController.value = null
        _activeSessionId.value = null
        _pendingIncomingCall.value = null

        VoiceCallService.hangUp(applicationContext)

        signalingManager.stopAll()
        voiceWatchManager.stopAll()
        webRtcManager?.closePeerConnectionOnly()

        updateNotification("Trusted device can reconnect anytime · Tap Deactivate to turn off")

        serviceScope.launch {
            if (!endedSessionId.isNullOrEmpty()) {
                runCatching { signalingManager.endSession(endedSessionId, reason) }
            }
            if (!hostId.isNullOrEmpty()) {
                runCatching {
                    hostIdManager?.updateHeartbeat(
                        hostId = hostId,
                        online = true,
                        sharingActive = false,
                        accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                    )
                }
            }
        }
    }

    private fun stopSharingAndCleanup(reason: String) {
        if (isStoppingAll) return
        isStoppingAll = true

        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _isStandbyReady.value = false
        _trustedControllerUid.value = null
        _activeController.value = null
        _activeSessionId.value = null
        _pendingIncomingCall.value = null
        _deactivatedByServiceCount.value = _deactivatedByServiceCount.value + 1

        VoiceCallService.hangUp(applicationContext)

        standbyHeartbeatJob?.cancel()
        standbyHeartbeatJob = null

        val sessionId = currentSessionId
        val hostId = currentHostId
        currentSessionId = null
        autoReconnectingSessionId = null

        signalingManager.stopAll()
        voiceWatchManager.stopAll()
        standbySignalingManager.stopAll()
        webRtcManager?.stop()
        webRtcManager = null

        val uid = FirebaseAuth.getInstance().currentUser?.uid

        serviceScope.launch {
            try {
                withTimeoutOrNull(2500L) {
                    if (!sessionId.isNullOrEmpty()) {
                        runCatching { signalingManager.endSession(sessionId, reason) }
                    }
                    if (!uid.isNullOrEmpty() && !hostId.isNullOrEmpty()) {
                        runCatching { signalingManager.endAllOpenSessionsForHost(uid, hostId, reason) }
                    }
                    if (!hostId.isNullOrEmpty()) {
                        runCatching {
                            hostIdManager?.updateHeartbeat(
                                hostId = hostId,
                                online = false,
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
                description = "Visible indicator whenever your screen is being shared or ready for trusted reconnect."
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isStoppingAll = true
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _isStandbyReady.value = false
        _trustedControllerUid.value = null
        _activeController.value = null
        _activeSessionId.value = null
        _pendingIncomingCall.value = null
        VoiceCallService.hangUp(applicationContext)
        standbyHeartbeatJob?.cancel()
        signalingManager.stopAll()
        voiceWatchManager.stopAll()
        standbySignalingManager.stopAll()
        webRtcManager?.stop()
        webRtcManager = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
