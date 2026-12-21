package com.apstudio.sentieri.layer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.drawable.BitmapDrawable
import androidx.core.graphics.toColorInt
import org.osmdroid.bonuspack.clustering.MarkerClusterer
import org.osmdroid.bonuspack.clustering.StaticCluster
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker

/**
 * Clusterer di marker ad alte prestazioni basato su griglia 2D adattiva (O(N)) e Viewport Culling.
 * Regola dinamicamente la dimensione della griglia in base al livello di zoom per evitare
 * la sovrapposizione confusa dei cluster a zoom bassi.
 */
class GridMarkerClusterer(context: Context) : MarkerClusterer() {

    private var baseGridSizeDp: Float = 70f
    private var maxClusteringZoomLevel: Int = 17
    var clusterColor: Int = "#0277BD".toColorInt()
    var onSingleMarkerClick: ((String) -> Unit)? = null

    private var lastZoomLevel: Double = -1.0
    private var lastLatNorth: Double = 0.0
    private var lastLonEast: Double = 0.0
    private var lastLatSouth: Double = 0.0
    private var lastLonWest: Double = 0.0

    private val density = context.resources.displayMetrics.density

    private val textPaint = Paint().apply {
        color = Color.WHITE
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    fun setGridSize(sizeDp: Int) {
        this.baseGridSizeDp = sizeDp.toFloat()
    }

    fun setMaxClusteringZoomLevel(zoom: Int) {
        this.maxClusteringZoomLevel = zoom
    }

    override fun add(marker: Marker) {
        mItems.add(marker)
    }

    /**
     * Calcola la dimensione effettiva della griglia in pixel in base al livello di zoom.
     * A zoom bassi (vista distante) aumenta la dimensione della griglia per raggruppare
     * i punti in cluster regionali più ampi, evitando la sovrapposizione delle icone.
     */
    private fun getEffectiveGridSize(zoomLevel: Int): Int {
        val multiplier = when {
            zoomLevel < 7 -> 2.6f
            zoomLevel < 9 -> 2.1f
            zoomLevel < 11 -> 1.7f
            zoomLevel < 13 -> 1.3f
            else -> 1.0f
        }
        return (baseGridSizeDp * multiplier * density).toInt()
    }

    override fun clusterer(mapView: MapView): ArrayList<StaticCluster> {
        val clusters = ArrayList<StaticCluster>()
        if (mItems.isEmpty()) return clusters

        val zoomLevel = mapView.zoomLevelDouble.toInt()
        val projection = mapView.projection
        val boundingBox = mapView.boundingBox

        if (zoomLevel > maxClusteringZoomLevel) {
            for (marker in mItems) {
                if (boundingBox.contains(marker.position)) {
                    val cluster = StaticCluster(marker.position)
                    cluster.add(marker)
                    clusters.add(cluster)
                }
            }
            return clusters
        }

        val effectiveGridSize = getEffectiveGridSize(zoomLevel)
        val gridMap = HashMap<Long, StaticCluster>()
        val point = Point()

        for (marker in mItems) {
            if (!boundingBox.contains(marker.position)) continue

            projection.toPixels(marker.position, point)
            val cellX = (point.x / effectiveGridSize).toLong()
            val cellY = (point.y / effectiveGridSize).toLong()
            val cellKey = (cellX shl 32) or (cellY and 0xFFFFFFFFL)

            var cluster = gridMap[cellKey]
            if (cluster == null) {
                cluster = StaticCluster(marker.position)
                gridMap[cellKey] = cluster
                clusters.add(cluster)
            }
            cluster.add(marker)
        }

        // Ricalcola la posizione media per i cluster con più elementi
        for (cluster in clusters) {
            if (cluster.size > 1) {
                var sumLat = 0.0
                var sumLon = 0.0
                for (i in 0 until cluster.size) {
                    val m = cluster.getItem(i)
                    sumLat += m.position.latitude
                    sumLon += m.position.longitude
                }
                cluster.position = GeoPoint(sumLat / cluster.size, sumLon / cluster.size)
            }
        }

        return clusters
    }

    override fun buildClusterMarker(cluster: StaticCluster, mapView: MapView): Marker {
        val m = Marker(mapView)
        m.position = cluster.position
        val zoomLevel = mapView.zoomLevelDouble.toInt()

        if (cluster.size == 1) {
            val singleMarker = cluster.getItem(0)
            if (zoomLevel < 11) {
                // Ad un livello di zoom basso, usa un punto compatto anziché l'icona completa per evitare confusione
                val dotIcon = createSinglePointDot()
                m.icon = BitmapDrawable(mapView.resources, dotIcon)
                m.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            } else {
                m.icon = singleMarker.icon
                m.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            }
            m.title = singleMarker.title
            m.snippet = singleMarker.snippet
            m.subDescription = singleMarker.subDescription
            m.relatedObject = singleMarker.relatedObject
            m.setOnMarkerClickListener { clickedMarker, _ ->
                if (!clickedMarker.title.isNullOrEmpty()) {
                    onSingleMarkerClick?.invoke(clickedMarker.title)
                }
                true
            }
        } else {
            val icon = createClusterIcon(cluster.size)
            m.icon = BitmapDrawable(mapView.resources, icon)
            m.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
            m.title = "${cluster.size} elementi"
            m.setOnMarkerClickListener { _, mv ->
                mv.controller.animateTo(cluster.position, mv.zoomLevelDouble + 2.0, 500L)
                true
            }
        }
        return m
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return

        val currentZoom = mapView.zoomLevelDouble
        val bb = mapView.boundingBox

        val hasMoved = currentZoom != lastZoomLevel ||
                bb.latNorth != lastLatNorth ||
                bb.lonEast != lastLonEast ||
                bb.latSouth != lastLatSouth ||
                bb.lonWest != lastLonWest

        if (hasMoved) {
            mClusters = clusterer(mapView)
            lastZoomLevel = currentZoom
            lastLatNorth = bb.latNorth
            lastLonEast = bb.lonEast
            lastLatSouth = bb.latSouth
            lastLonWest = bb.lonWest
        }

        renderer(mClusters, canvas, mapView)
    }

    override fun renderer(clusters: ArrayList<StaticCluster>, canvas: Canvas, mapView: MapView) {
        for (cluster in clusters) {
            if (cluster.marker == null) {
                cluster.marker = buildClusterMarker(cluster, mapView)
            }
            cluster.marker.draw(canvas, mapView, false)
        }
    }

    /**
     * Disegna un cerchio dinamico per il cluster con stile moderno e contatore perfettamente centrate.
     */
    private fun createClusterIcon(count: Int): Bitmap {
        val diameterDp = when {
            count < 10 -> 34f
            count < 100 -> 40f
            count < 1000 -> 46f
            else -> 52f
        }
        val size = (diameterDp * density).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val center = size / 2f
        val radius = center - (1.5f * density)

        // Anello esterno trasparente per alone visivo con il colore del layer
        val outerColor = (clusterColor and 0x00FFFFFF) or 0x25000000
        val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = outerColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(center, center, center, outerPaint)

        // Cerchio principale interno con il colore del layer
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = clusterColor
            style = Paint.Style.FILL
        }
        canvas.drawCircle(center, center, radius, circlePaint)

        // Bordo bianco pulito per stacco grafico
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }
        canvas.drawCircle(center, center, radius, strokePaint)

        // Testo del contatore
        val text = if (count > 9999) "${count / 1000}k" else count.toString()
        textPaint.textSize = (if (text.length > 3) 11f else 13f) * density
        val textY = center - ((textPaint.descent() + textPaint.ascent()) / 2f)
        canvas.drawText(text, center, textY, textPaint)

        return bitmap
    }

    /**
     * Disegna un pallino compatto per i singoli elementi a zoom bassi.
     */
    private fun createSinglePointDot(): Bitmap {
        val size = (12 * density).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val center = size / 2f

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = clusterColor
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }

        canvas.drawCircle(center, center, center - (1f * density), fillPaint)
        canvas.drawCircle(center, center, center - (1f * density), strokePaint)
        return bitmap
    }
}
