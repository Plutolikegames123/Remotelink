package com.remotelink.host

import android.content.Context
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.firebase.FirebaseApp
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

    fun getSavedHostId(): String? = prefs.getString("host_id", null)

    fun formatHostId(raw: String): String {
        if (raw.length != 9) return raw
        return "${raw.substring(0, 3)}-${raw.substring(3, 6)}-${raw.substring(6, 9)}"
    }

    private fun generateNineDigitId(): String {
        val number = 100_000_000 + random.nextInt(900_000_000)
        return number.toString()
    }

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

    suspend fun ensureRegisteredHost(
        ownerUid: String,
        online: Boolean,
        sharingActive: Boolean,
        accessibilityEnabled: Boolean
    ): String {
        val (screenW, screenH) = getScreenDimensions()
        val deviceName = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
            .trim()
            .take(64)
            .ifEmpty { "Android Device" }
        val deviceModel = Build.MODEL.take(64).ifEmpty { "Android" }
        val androidVersion = "Android ${Build.VERSION.RELEASE}".take(32)

        val existingId = getSavedHostId()
        if (existingId != null && existingId.matches(Regex("^[0-9]{9}$"))) {
            val docRef = db.collection("hosts").document(existingId)
            val snap = docRef.get().await()
            if (snap.exists()) {
                val docOwner = snap.getString("ownerUid")
                if (docOwner == ownerUid) {
                    docRef.update(
                        mapOf(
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
                    return existingId
                }
            } else {
                createHostDocument(
                    hostId = existingId,
                    ownerUid = ownerUid,
                    deviceName = deviceName,
                    deviceModel = deviceModel,
                    androidVersion = androidVersion,
                    screenW = screenW,
                    screenH = screenH,
                    online = online,
                    sharingActive = sharingActive,
                    accessibilityEnabled = accessibilityEnabled
                )
                return existingId
            }
        }

        // Allocate a fresh unique 9-digit Host ID and guard against active collisions
        repeat(10) {
            val candidateId = generateNineDigitId()
            val docRef = db.collection("hosts").document(candidateId)
            val snap = docRef.get().await()
            if (!snap.exists()) {
                createHostDocument(
                    hostId = candidateId,
                    ownerUid = ownerUid,
                    deviceName = deviceName,
                    deviceModel = deviceModel,
                    androidVersion = androidVersion,
                    screenW = screenW,
                    screenH = screenH,
                    online = online,
                    sharingActive = sharingActive,
                    accessibilityEnabled = accessibilityEnabled
                )
                prefs.edit().putString("host_id", candidateId).apply()
                return candidateId
            }
        }

        throw IllegalStateException("Unable to allocate a unique Host ID after multiple attempts.")
    }

    private suspend fun createHostDocument(
        hostId: String,
        ownerUid: String,
        deviceName: String,
        deviceModel: String,
        androidVersion: String,
        screenW: Int,
        screenH: Int,
        online: Boolean,
        sharingActive: Boolean,
        accessibilityEnabled: Boolean
    ) {
        val payload = hashMapOf(
            "hostId" to hostId,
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
        db.collection("hosts").document(hostId).set(payload).await()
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
}
