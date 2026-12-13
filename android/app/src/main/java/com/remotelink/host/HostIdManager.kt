package com.remotelink.host

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.firebase.FirebaseApp
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.tasks.await
import java.security.SecureRandom

class HostIdManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("remotelink_host_prefs", Context.MODE_PRIVATE)
    private val db: FirebaseFirestore by lazy {
        FirebaseFirestore.getInstance(FirebaseApp.getInstance(), BuildConfig.FIRESTORE_DATABASE_ID)
    }
    private val random = SecureRandom()

    fun getSavedHostId(): String = prefs.getString("host_id_3", "123") ?: "123"

    fun saveHostId(id: String) {
        prefs.edit().putString("host_id_3", id).apply()
    }

    fun generateThreeDigitId(): String = (100 + random.nextInt(900)).toString()

    private fun getScreenDimensions(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width().coerceIn(100, 10000), bounds.height().coerceIn(100, 10000))
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
            Pair(metrics.widthPixels.coerceIn(100, 10000), metrics.heightPixels.coerceIn(100, 10000))
        }
    }

    suspend fun registerHostId(
        desiredId: String,
        ownerUid: String,
        online: Boolean,
        sharingActive: Boolean,
        accessibilityEnabled: Boolean
    ): String {
        val cleanId = desiredId.filter { it.isDigit() }.take(3)
        require(cleanId.length == 3) { "Host ID must be exactly 3 digits (e.g. 123)." }

        val (screenW, screenH) = getScreenDimensions()
        val deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
            .trim()
            .take(64)
            .ifEmpty { "Android Device" }
        val deviceModel = Build.MODEL.take(64).ifEmpty { "Android" }
        val androidVersion = "Android ${Build.VERSION.RELEASE}".take(32)

        val docRef = db.collection("hosts").document(cleanId)
        val snap = docRef.get().await()

        if (!snap.exists()) {
            docRef.set(
                hashMapOf(
                    "hostId" to cleanId,
                    "ownerUid" to ownerUid,
                    "deviceName" to deviceName,
                    "deviceModel" to deviceModel,
                    "androidVersion" to androidVersion,
                    "screenWidth" to screenW,
                    "screenHeight" to screenH,
                    "online" to online,
                    "sharingActive" to sharingActive,
                    "accessibilityEnabled" to accessibilityEnabled,
                    "lastHeartbeat" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            saveHostId(cleanId)
            return cleanId
        }

        val docOwner = snap.getString("ownerUid") ?: ""
        val docOnline = snap.getBoolean("online") ?: false
        val lastHb = snap.getTimestamp("lastHeartbeat") ?: Timestamp(0L, 0)
        val isStale = (Timestamp.now().seconds - lastHb.seconds) > 120

        if (docOwner != ownerUid && docOnline && !isStale) {
            throw IllegalStateException("ID $cleanId is currently active on another device. Tap New for another 3-digit ID.")
        }

        docRef.update(
            mapOf(
                "ownerUid" to ownerUid,
                "deviceName" to deviceName,
                "deviceModel" to deviceModel,
                "androidVersion" to androidVersion,
                "screenWidth" to screenW,
                "screenHeight" to screenH,
                "online" to online,
                "sharingActive" to sharingActive,
                "accessibilityEnabled" to accessibilityEnabled,
                "lastHeartbeat" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()

        saveHostId(cleanId)
        return cleanId
    }

    suspend fun updateHeartbeat(
        hostId: String,
        online: Boolean,
        sharingActive: Boolean,
        accessibilityEnabled: Boolean
    ) {
        val (screenW, screenH) = getScreenDimensions()
        db.collection("hosts").document(hostId).update(
            mapOf(
                "screenWidth" to screenW,
                "screenHeight" to screenH,
                "online" to online,
                "sharingActive" to sharingActive,
                "accessibilityEnabled" to accessibilityEnabled,
                "lastHeartbeat" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }

    suspend fun updateSharingStatus(
        hostId: String,
        sharingActive: Boolean,
        accessibilityEnabled: Boolean
    ) {
        db.collection("hosts").document(hostId).update(
            mapOf(
                "sharingActive" to sharingActive,
                "accessibilityEnabled" to accessibilityEnabled,
                "lastHeartbeat" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        ).await()
    }
}
