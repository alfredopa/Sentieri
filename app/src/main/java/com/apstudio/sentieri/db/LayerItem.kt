package com.apstudio.sentieri.db

import android.net.Uri
import androidx.annotation.Keep

@Keep
data class LayerItem(
    val nome: String,
    var abilitato: Boolean,
    var direzione: Boolean,
    var segui: Boolean,
    val distanza: Float,
    val ascesa: Int,
    val discesa: Int,
    var mostraPendenza: Boolean = true,
    val punti: List<org.osmdroid.util.GeoPoint> = emptyList(),
    var waypoints: List<net.federicomatera.agpxp.models.WayPoint> = emptyList(),
    var fotos: List<Uri> = emptyList(),
    var isPolygon: Boolean = false,
    var isWayPoint: Boolean = false,
    var isStreet: Boolean = false,
    var multiSegments: List<List<org.osmdroid.util.GeoPoint>> = emptyList(),
    // Campi di cache precalcolati per velocizzare calculateRemainingStats
    var distanzeCumulative: List<Double> = emptyList(),
    var asceseCumulative: List<Double> = emptyList(),
    var disceseCumulative: List<Double> = emptyList(),
    var turnInstructions: List<TurnInstruction> = emptyList(),
    val id: Int? = null,
    var dataOra: String = "",
    var dataFine: String = ""
)
