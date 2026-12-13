package com.remotelink.host

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signalingManager = FirebaseSignalingManager()
    private var webRtcManager: WebRtcHostManager? = null
    private var hostIdManager: HostIdManager? = null

    private var currentSessionId: String? = null
    private var currentHostId: String? = null
    private var lastAppliedAnswer: String = ""

    override fun onCreate() {
        super.onCreate()
        hostIdManager = HostIdManager(applicationContext)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharingAndCleanup("Host stopped sharing")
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
            .setContentTitle("RemoteLink Screen Sharing Active")
            .setContentText("$controllerLabel is viewing & controlling this phone")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Sharing", stopIntent)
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
        _isSharing.value = true
        _activeController.value = controllerLabel
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = true

        val rtc = WebRtcHostManager(
            context = applicationContext,
            onOfferCreated = { sdp, resolution ->
                serviceScope.launch {
                    runCatching {
                        signalingManager.publishOffer(sessionId, sdp, resolution)
                    }
                }
            },
            onLocalIceCandidate = { cand ->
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
                if (state == org.webrtc.PeerConnection.IceConnectionState.CLOSED) {
                    stopSharingAndCleanup("WebRTC peer closed")
                }
            },
            onProjectionRevoked = {
                stopSharingAndCleanup("System screen capture permission revoked")
            }
        )
        webRtcManager = rtc

        serviceScope.launch {
            runCatching {
                hostIdManager?.updateHeartbeat(
                    hostId = hostId,
                    online = true,
                    sharingActive = true,
                    accessibilityEnabled = RemoteControlAccessibilityService.isEnabled.value
                )
                rtc.startSession(mediaProjectionResultData)
            }.onFailure {
                stopSharingAndCleanup("Failed to start screen capture")
            }
        }

        signalingManager.listenForControllerIce(sessionId) { cand ->
            webRtcManager?.addRemoteIceCandidate(cand)
        }

        signalingManager.listenForHostSessions(
            hostUid = uid,
            hostId = hostId,
            onSessionChanged = { session ->
                if (session == null || session.sessionId != sessionId) {
                    stopSharingAndCleanup("Session ended by controller")
                    return@listenForHostSessions
                }
                if (session.answerType == "answer" && session.answerSdp.isNotEmpty() && session.answerSdp != lastAppliedAnswer) {
                    lastAppliedAnswer = session.answerSdp
                    webRtcManager?.applyRemoteAnswer(session.answerSdp)
                }
            },
            onError = {
                stopSharingAndCleanup("Signaling connection lost")
            }
        )
    }

    private fun stopSharingAndCleanup(reason: String) {
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _activeController.value = null

        val sessionId = currentSessionId
        val hostId = currentHostId
        currentSessionId = null

        signalingManager.stopAll()
        webRtcManager?.stop()
        webRtcManager = null

        serviceScope.launch {
            if (!sessionId.isNullOrEmpty()) {
                runCatching { signalingManager.endSession(sessionId, reason) }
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
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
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
        RemoteControlAccessibilityService.isRemoteSessionAuthorized = false
        _isSharing.value = false
        _activeController.value = null
        signalingManager.stopAll()
        webRtcManager?.stop()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
