package com.apstudio.sentieri.layer

import androidx.annotation.Keep
import org.osmdroid.views.overlay.Overlay

@Keep
data class FeatureTableInfo(
    val name: String,
    var isVisible: Boolean = false,
    val descrTabella: String,
    // val numRecord: Int,
    val colore: String,
    var readData: Boolean = false,
    val clusterIconResId: Int = 0,// ID risorsa per l'icona del cluster (opzionale)
    val iconResId: Int = 0, // ID risorsa per l'icona dei marker del layer (opzionale)
    var useCluster: Boolean = true, // Se true usa GridMarkerClusterer, altrimenti SimpleFastPointOverlay
    var listOverlay: MutableList<Overlay>? = null
)