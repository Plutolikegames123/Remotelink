package com.remotelink.host

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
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

enum class VoiceCallUiState {
    IDLE,
    CALLING,
    CONNECTED
}

class VoiceCallService : Service() {

    companion object {
        const val ACTION_START_OUTGOING = "com.remotelink.host.ACTION_VOICE_START"
        const val ACTION_ANSWER_INCOMING = "com.remotelink.host.ACTION_VOICE_ANSWER"
        const val ACTION_HANGUP = "com.remotelink.host.ACTION_VOICE_HANGUP"
        const val EXTRA_SESSION_ID = "extra_voice_session_id"
        const val EXTRA_CALL_ID = "extra_voice_call_id"
        const val EXTRA_OFFER_SDP = "extra_voice_offer_sdp"

        private const val CHANNEL_ID = "remotelink_voice_channel"
        private const val NOTIFICATION_ID = 4103

        private val _callState = MutableStateFlow(VoiceCallUiState.IDLE)
        val callState: StateFlow<VoiceCallUiState> = _callState

        private val _connectedAtMs = MutableStateFlow(0L)
        val connectedAtMs: StateFlow<Long> = _connectedAtMs

        fun startOutgoing(context: Context, sessionId: String) {
            val intent = Intent(context, VoiceCallService::class.java).apply {
                action = ACTION_START_OUTGOING
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun answerIncoming(context: Context, sessionId: String, callId: String, offerSdp: String) {
            val intent = Intent(context, VoiceCallService::class.java).apply {
                action = ACTION_ANSWER_INCOMING
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_OFFER_SDP, offerSdp)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun hangUp(context: Context) {
            if (_callState.value == VoiceCallUiState.IDLE) return
            val intent = Intent(context, VoiceCallService::class.java).apply {
                action = ACTION_HANGUP
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signalingManager = FirebaseSignalingManager()
    private var voiceManager: WebRtcVoiceManager? = null
    private var currentSessionId: String? = null
    private var currentCallId: String? = null
    private var lastAppliedAnswer: String = ""
    @Volatile
    private var activeCallObserved = false

    @Volatile
    private var isStopping = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HANGUP -> {
                stopCallAndCleanup()
                return START_NOT_STICKY
            }
            ACTION_START_OUTGOING -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
                if (sessionId.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isStopping = false
                startForegroundNotification("Connecting audio call...")
                beginOutgoing(sessionId)
            }
            ACTION_ANSWER_INCOMING -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: ""
                val callId = intent.getStringExtra(EXTRA_CALL_ID) ?: ""
                val offerSdp = intent.getStringExtra(EXTRA_OFFER_SDP) ?: ""
                if (sessionId.isEmpty() || callId.isEmpty() || offerSdp.isEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isStopping = false
                startForegroundNotification("Audio call active")
                beginAnswer(sessionId, callId, offerSdp)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification(statusText: String) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val hangUpIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, VoiceCallService::class.java).apply { action = ACTION_HANGUP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("RemoteLink Audio Call")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setOngoing(true)
            .setUsesChronometer(_callState.value == VoiceCallUiState.CONNECTED)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Hang Up", hangUpIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setAudioCallRouting(active: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            if (active) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
                am.mode = AudioManager.MODE_NORMAL
            }
        }
    }

    private fun beginOutgoing(sessionId: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: run {
            stopCallAndCleanup()
            return
        }
        val callId = "vc_${System.currentTimeMillis()}"
        activeCallObserved = false
        prepareManager(sessionId, callId, uid, remoteRole = "controller")
        _callState.value = VoiceCallUiState.CALLING
        _connectedAtMs.value = System.currentTimeMillis()
        setAudioCallRouting(true)

        serviceScope.launch {
            runCatching {
                voiceManager?.startOutgoingCall()
            }.onFailure {
                stopCallAndCleanup()
            }
        }

        listenCallSignaling(sessionId, callId)
    }

    private fun beginAnswer(sessionId: String, callId: String, offerSdp: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: run {
            stopCallAndCleanup()
            return
        }
        activeCallObserved = true
        prepareManager(sessionId, callId, uid, remoteRole = "controller")
        _callState.value = VoiceCallUiState.CONNECTED
        _connectedAtMs.value = System.currentTimeMillis()
        setAudioCallRouting(true)

        serviceScope.launch {
            runCatching {
                voiceManager?.answerIncomingCall(offerSdp)
            }.onFailure {
                stopCallAndCleanup()
            }
        }

        listenCallSignaling(sessionId, callId)
    }

    private fun prepareManager(sessionId: String, callId: String, uid: String, remoteRole: String) {
        signalingManager.stopVoiceListeners()
        voiceManager?.stop()
        currentSessionId = sessionId
        currentCallId = callId
        lastAppliedAnswer = ""

        voiceManager = WebRtcVoiceManager(
            context = applicationContext,
            onOfferCreated = { sdp ->
                if (isStopping) return@WebRtcVoiceManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.startHostVoiceCall(sessionId, callId, uid, sdp)
                        activeCallObserved = true
                    }.onFailure {
                        stopCallAndCleanup()
                    }
                }
            },
            onAnswerCreated = { sdp ->
                if (isStopping) return@WebRtcVoiceManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.answerVoiceCall(sessionId, sdp)
                        _callState.value = VoiceCallUiState.CONNECTED
                        _connectedAtMs.value = System.currentTimeMillis()
                        startForegroundNotification("Audio call active")
                    }
                }
            },
            onLocalIceCandidate = { cand ->
                if (isStopping) return@WebRtcVoiceManager
                serviceScope.launch {
                    runCatching {
                        signalingManager.addHostVoiceIce(
                            sessionId = sessionId,
                            callId = callId,
                            hostUid = uid,
                            candidate = cand.sdp,
                            sdpMid = cand.sdpMid ?: "0",
                            sdpMLineIndex = cand.sdpMLineIndex
                        )
                    }
                }
            },
            onIceStateChanged = { state ->
                if (state == PeerConnection.IceConnectionState.CONNECTED ||
                    state == PeerConnection.IceConnectionState.COMPLETED
                ) {
                    if (_callState.value != VoiceCallUiState.CONNECTED) {
                        _callState.value = VoiceCallUiState.CONNECTED
                        _connectedAtMs.value = System.currentTimeMillis()
                    }
                } else if (state == PeerConnection.IceConnectionState.FAILED ||
                    state == PeerConnection.IceConnectionState.CLOSED
                ) {
                    serviceScope.launch {
                        stopCallAndCleanup()
                    }
                }
            }
        )

        signalingManager.listenForVoiceIce(sessionId, callId, remoteRole) { cand ->
            if (!isStopping) {
                voiceManager?.addRemoteIceCandidate(cand)
            }
        }
    }

    private fun listenCallSignaling(sessionId: String, callId: String) {
        signalingManager.listenToVoiceCall(sessionId) { doc ->
            if (isStopping) return@listenToVoiceCall
            if (doc != null && doc.callId == callId) {
                activeCallObserved = true
                if (doc.status == "ended") {
                    stopCallAndCleanup(skipRemoteUpdate = true)
                    return@listenToVoiceCall
                }
                if (doc.status == "connected" && doc.answerSdp.isNotEmpty() && doc.answerSdp != lastAppliedAnswer) {
                    lastAppliedAnswer = doc.answerSdp
                    voiceManager?.applyRemoteAnswer(doc.answerSdp)
                    _callState.value = VoiceCallUiState.CONNECTED
                    _connectedAtMs.value = System.currentTimeMillis()
                    startForegroundNotification("Audio call active")
                }
            } else if (activeCallObserved) {
                stopCallAndCleanup(skipRemoteUpdate = doc?.status == "ended")
            }
        }
    }

    private fun stopCallAndCleanup(skipRemoteUpdate: Boolean = false) {
        if (isStopping) return
        isStopping = true

        _callState.value = VoiceCallUiState.IDLE
        _connectedAtMs.value = 0L
        setAudioCallRouting(false)

        val sessionId = currentSessionId
        currentSessionId = null
        currentCallId = null

        signalingManager.stopVoiceListeners()
        voiceManager?.stop()
        voiceManager = null

        serviceScope.launch {
            try {
                if (!skipRemoteUpdate && !sessionId.isNullOrEmpty()) {
                    withTimeoutOrNull(2000L) {
                        runCatching { signalingManager.endVoiceCall(sessionId) }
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
                "RemoteLink Audio Call",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Active audio call indicator and Hang Up control."
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isStopping = true
        _callState.value = VoiceCallUiState.IDLE
        _connectedAtMs.value = 0L
        setAudioCallRouting(false)
        signalingManager.stopAll()
        voiceManager?.stop()
        voiceManager = null
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
