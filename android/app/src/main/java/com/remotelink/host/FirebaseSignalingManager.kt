package com.remotelink.host

import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.tasks.await

data class RemoteSessionDoc(
    val sessionId: String,
    val hostId: String,
    val hostUid: String,
    val controllerUid: String,
    val controllerLabel: String,
    val status: String,
    val answerSdp: String,
    val answerType: String
)

data class RemoteIceCandidate(
    val id: String,
    val candidate: String,
    val sdpMid: String,
    val sdpMLineIndex: Int
)

class FirebaseSignalingManager {

    private val db: FirebaseFirestore by lazy {
        FirebaseFirestore.getInstance(FirebaseApp.getInstance(), BuildConfig.FIRESTORE_DATABASE_ID)
    }

    private var sessionsListener: ListenerRegistration? = null
    private var iceListener: ListenerRegistration? = null

    fun listenForHostSessions(
        hostUid: String,
        hostId: String,
        onSessionChanged: (RemoteSessionDoc?) -> Unit,
        onError: (Exception) -> Unit
    ) {
        sessionsListener?.remove()
        sessionsListener = db.collection("sessions")
            .whereEqualTo("hostUid", hostUid)
            .whereEqualTo("hostId", hostId)
            .whereIn("status", listOf("pending", "approved", "active"))
            .limit(5)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    onError(error)
                    return@addSnapshotListener
                }
                val doc = snapshot?.documents?.firstOrNull()
                if (doc == null || !doc.exists()) {
                    onSessionChanged(null)
                    return@addSnapshotListener
                }
                onSessionChanged(
                    RemoteSessionDoc(
                        sessionId = doc.getString("sessionId") ?: doc.id,
                        hostId = doc.getString("hostId") ?: "",
                        hostUid = doc.getString("hostUid") ?: "",
                        controllerUid = doc.getString("controllerUid") ?: "",
                        controllerLabel = doc.getString("controllerLabel") ?: "Remote Controller",
                        status = doc.getString("status") ?: "",
                        answerSdp = doc.getString("answerSdp") ?: "",
                        answerType = doc.getString("answerType") ?: ""
                    )
                )
            }
    }

    fun listenForControllerIce(
        sessionId: String,
        onCandidate: (RemoteIceCandidate) -> Unit
    ) {
        iceListener?.remove()
        val seenIds = HashSet<String>()
        iceListener = db.collection("sessions")
            .document(sessionId)
            .collection("iceCandidates")
            .whereEqualTo("role", "controller")
            .limit(100)
            .addSnapshotListener { snapshot, _ ->
                snapshot?.documentChanges?.forEach { change ->
                    val doc = change.document
                    if (seenIds.add(doc.id)) {
                        val cand = doc.getString("candidate") ?: return@forEach
                        val sdpMid = doc.getString("sdpMid") ?: "0"
                        val sdpMLineIndex = (doc.getLong("sdpMLineIndex") ?: 0L).toInt()
                        onCandidate(RemoteIceCandidate(doc.id, cand, sdpMid, sdpMLineIndex))
                    }
                }
            }
    }

    suspend fun approveSession(sessionId: String) {
        db.collection("sessions").document(sessionId).update(
            mapOf(
                "status" to "approved",
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun rejectSession(sessionId: String, reason: String = "Host declined request") {
        db.collection("sessions").document(sessionId).update(
            mapOf(
                "status" to "rejected",
                "endedBy" to "host",
                "endReason" to reason.take(128),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun publishOffer(sessionId: String, sdp: String, resolution: String) {
        db.collection("sessions").document(sessionId).update(
            mapOf(
                "offerSdp" to sdp,
                "offerType" to "offer",
                "hostResolution" to resolution.take(32),
                "status" to "approved",
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun endSession(sessionId: String, reason: String = "Host stopped sharing") {
        db.collection("sessions").document(sessionId).update(
            mapOf(
                "status" to "ended",
                "endedBy" to "host",
                "endReason" to reason.take(128),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun addHostIceCandidate(
        sessionId: String,
        hostUid: String,
        candidate: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ) {
        db.collection("sessions")
            .document(sessionId)
            .collection("iceCandidates")
            .add(
                mapOf(
                    "senderUid" to hostUid,
                    "role" to "host",
                    "candidate" to candidate.take(2048),
                    "sdpMid" to sdpMid.take(64),
                    "sdpMLineIndex" to sdpMLineIndex,
                    "createdAt" to FieldValue.serverTimestamp()
                )
            )
            .await()
    }

    fun stopIceListener() {
        iceListener?.remove()
        iceListener = null
    }

    fun stopAll() {
        sessionsListener?.remove()
        sessionsListener = null
        stopIceListener()
    }
}
