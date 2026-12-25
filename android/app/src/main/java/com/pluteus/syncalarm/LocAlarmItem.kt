package com.pluteus.syncalarm

import com.google.firebase.firestore.DocumentSnapshot

/** 位置アラーム。users/{uid}/locAlarms/{id}（PWA版と共通）。 */
data class LocAlarmItem(
    val id: String,
    val label: String,
    val lat: Double,
    val lng: Double,
    val radiusM: Long,
    val enabled: Boolean,
    val finished: Boolean
) {
    companion object {
        fun fromDoc(d: DocumentSnapshot): LocAlarmItem = LocAlarmItem(
            id = d.id,
            label = d.getString("label") ?: "",
            lat = d.getDouble("lat") ?: 0.0,
            lng = d.getDouble("lng") ?: 0.0,
            radiusM = d.getLong("radiusM") ?: 500L,
            enabled = d.getBoolean("enabled") ?: false,
            finished = d.get("finishedAt") != null
        )
    }
}
