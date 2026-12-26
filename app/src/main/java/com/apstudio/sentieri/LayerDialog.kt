package com.apstudio.sentieri

import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toDrawable
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.apstudio.sentieri.db.OnLayerClickListener
import com.apstudio.sentieri.db.SentieriDB
import com.apstudio.sentieri.db.SentieriRepo
import com.github.mikephil.charting.charts.LineChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.ValueFormatter

// visualizza le tracce caricate nella mappa
class LayerDialog : Fragment() {
    private val viewModel: SentieriViewModel by activityViewModels {
        val application = requireActivity().application
        // 1. Ottieni una singola istanza del database
        val database = SentieriDB.getInstance(application)
        // 2. Crea il repository passando TUTTI i DAO richiesti
        val repository = SentieriRepo(
            sentieriDao = database.sentieriDao(),
            trackDao = database.trackDao(),
            poiDao = database.poiDao(),
            fotoPoiDao = database.fotoPoiDao()
        )
        // 3. Crea la factory con il repository e l'applicazione
        SentieriFactory(repository, application)
    }

    private var rcvLayer: RecyclerView? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val view = layoutInflater.inflate(R.layout.dialog_layer, container, false)
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val recyclerView = view.findViewById<RecyclerView>(R.id.rcvLayer)
        rcvLayer = recyclerView
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        val layerAdapter = LayerAdapter(viewModel.layerItems)
        //Log.d("listaTracce", "LayerDialog onViewCreated ${viewModel.layerItems.size}")
        recyclerView.adapter = layerAdapter
        
        layerAdapter.setOnItemClickListener(object : OnLayerClickListener {

            override fun onswcVisibileClick(position: Int, isChecked: Boolean) {
                viewModel.layerItems[position].abilitato = isChecked
                viewModel.requestMapInvalidate()
            }

            override fun onswcDirezioneClick(position: Int, isChecked: Boolean) {
                viewModel.layerItems[position].direzione = isChecked
                viewModel.requestMapInvalidate()
            }

            override fun onswcQuotaPendenzaClick(position: Int, isChecked: Boolean) {
                viewModel.layerItems[position].mostraPendenza = isChecked
                viewModel.requestMapInvalidate()
            }

            override fun onbtnSeguiClick(position: Int) {
                val clickedItem = viewModel.layerItems[position]
                val isTurningOn = !clickedItem.segui

                if (isTurningOn) {
                    viewModel.tracciaDaSeguire = clickedItem.nome
                    // Aggiorna i valori di riferimento per il calcolo dei valori rimanenti
                    viewModel.trackDistanza = clickedItem.distanza
                    viewModel.trackAscesa = clickedItem.ascesa
                    viewModel.trackDiscesa = clickedItem.discesa

                    clickedItem.segui = true
                    for ((i, element) in viewModel.layerItems.withIndex()) {
                        if (i != position) element.segui = false
                    }
                } else {
                    viewModel.tracciaDaSeguire = ""
                    clickedItem.segui = false
                }
                recyclerView.adapter?.notifyDataSetChanged()
            }

            override fun onItemLongClick(position: Int) {
                val item = viewModel.layerItems[position]
                if (item.isPolygon || item.isWayPoint || item.isStreet) {
                    // Non mostrare il grafico o dettagli per poligoni, waypoint o strade
                    return
                }
                val builder = AlertDialog.Builder(requireContext(), R.style.AlertDialogCustom)
                with(builder) {
                    setTitle("Dati traccia\n${item.nome}")
                    val layout = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(40, 20, 40, 20)
                    }
                    
                    val dtInizioStr = if (item.dataOra.isNotBlank()) MapUtils.prnDataFromUtc(item.dataOra) else ""
                    val dtFineStr = if (item.dataFine.isNotBlank()) MapUtils.prnDataFromUtc(item.dataFine) else ""

                    val textDetails = StringBuilder().apply {
                        append("\nDistanza: ").append(String.format("%,d", item.distanza.toInt())).append(" m")
                        append("\nAscesa: ").append(String.format("%,d", item.ascesa)).append(" m")
                        append("\nDiscesa: ").append(String.format("%,d", item.discesa)).append(" m")
                        if (dtInizioStr.isNotBlank()) {
                            append("\nData inizio: ").append(dtInizioStr)
                        }
                        if (dtFineStr.isNotBlank()) {
                            append("\nData fine: ").append(dtFineStr)
                        }
                    }.toString()

                    val infoText = TextView(context).apply {
                        text = textDetails
                        textSize = 16f
                    }
                    layout.addView(infoText)

                    // CERCA IL LAYERITEM PER I PUNTI DEL GRAFICO
                    val targetName = item.nome.trim().lowercase()
                    val layerItem = viewModel.layerItems.find { it.nome.trim().lowercase() == targetName }

                    layerItem?.let { li ->
                        if (li.punti.isNotEmpty()) {
                            val chartEntries = MapUtils.getPuntiInterpolati(li.punti)
                            if (chartEntries.isNotEmpty()) {
                                val lineChart = LineChart(context).apply {
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        450 // Altezza per il grafico nel dialogo
                                    ).apply {
                                        topMargin = 20
                                    }
                                    description.isEnabled = false
                                    legend.isEnabled = false
                                    isDragEnabled = false
                                    setScaleEnabled(false)

                                    val textColor = ContextCompat.getColor(context, R.color.grafico_text_color)
                                    
                                    xAxis.apply {
                                        granularity = 1f
                                        this.position = XAxis.XAxisPosition.BOTTOM
                                        this.textColor = textColor
                                        valueFormatter = object : ValueFormatter() {
                                            override fun getFormattedValue(value: Float): String = "${value.toInt()} km"
                                        }
                                    }

                                    axisLeft.apply {
                                        this.textColor = textColor
                                        valueFormatter = object : ValueFormatter() {
                                            override fun getFormattedValue(value: Float): String = "${value.toInt()} m"
                                        }
                                    }
                                    axisRight.isEnabled = false

                                    val dataSet = LineDataSet(chartEntries, "Profilo Altimetrico").apply {
                                        color = Color.RED
                                        setDrawFilled(true)
                                        fillColor = Color.CYAN
                                        mode = LineDataSet.Mode.CUBIC_BEZIER
                                        setDrawCircles(false)
                                        setDrawValues(false)
                                        lineWidth = 2f
                                    }
                                    data = LineData(dataSet)
                                    invalidate()
                                }
                                layout.addView(lineChart)
                            }
                        }
                    }

                    setView(layout)
                    setPositiveButton("Chiudi", null)
                    show()
                }
            }
        })

        // Gestione dello swipe per rimuovere percorso e waypoint collegati
        val itemTouchHelperCallback = object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                return false
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val position = viewHolder.adapterPosition
                if (position != RecyclerView.NO_POSITION && position < viewModel.layerItems.size) {
                    val itemToRemove = viewModel.layerItems[position]

                    // 1. Rimuovi l'elemento dalla lista dei layer nel ViewModel
                    viewModel.layerItems.removeAt(position)

                    // 2. Se l'elemento rimosso era la traccia da seguire, resetta lo stato
                    if (itemToRemove.segui || viewModel.tracciaDaSeguire == itemToRemove.nome) {
                        viewModel.tracciaDaSeguire = ""
                        viewModel.trackDistanza = 0f
                        viewModel.trackAscesa = 0
                        viewModel.trackDiscesa = 0
                    }

                    // 3. Rimuovi eventuali waypoint associati dal ViewModel
                    if (itemToRemove.waypoints.isNotEmpty()) {
                        viewModel.wayPoint.removeAll { wp ->
                            itemToRemove.waypoints.any { itemWp ->
                                itemWp.latitude == wp.latitude && itemWp.longitude == wp.longitude
                            }
                        }
                    }

                    // 4. Notifica l'adapter dell'eliminazione
                    layerAdapter.notifyItemRemoved(position)

                    // 5. Richiedi il ridisegno della mappa per aggiornare percorsi e waypoint
                    viewModel.requestMapInvalidate()

                    Toast.makeText(requireContext(), "Percorso \"${itemToRemove.nome}\" rimosso", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onChildDraw(
                c: Canvas,
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                val itemView = viewHolder.itemView
                val background = Color.RED.toDrawable()
                val deleteIcon = ContextCompat.getDrawable(requireContext(), R.drawable.ic_delete)

                if (deleteIcon != null && dX != 0f) {
                    val iconMargin = (itemView.height - deleteIcon.intrinsicHeight) / 2
                    val iconTop = itemView.top + iconMargin
                    val iconBottom = iconTop + deleteIcon.intrinsicHeight

                    if (dX > 0) { // Swipe verso destra
                        background.setBounds(itemView.left, itemView.top, itemView.left + dX.toInt(), itemView.bottom)
                        val iconLeft = itemView.left + iconMargin
                        val iconRight = iconLeft + deleteIcon.intrinsicWidth
                        deleteIcon.setBounds(iconLeft, iconTop, iconRight, iconBottom)
                    } else { // Swipe verso sinistra
                        background.setBounds(itemView.right + dX.toInt(), itemView.top, itemView.right, itemView.bottom)
                        val iconRight = itemView.right - iconMargin
                        val iconLeft = iconRight - deleteIcon.intrinsicWidth
                        deleteIcon.setBounds(iconLeft, iconTop, iconRight, iconBottom)
                    }

                    background.draw(c)
                    deleteIcon.draw(c)
                }

                super.onChildDraw(c, recyclerView, viewHolder, dX, dY, actionState, isCurrentlyActive)
            }
        }

        val itemTouchHelper = ItemTouchHelper(itemTouchHelperCallback)
        itemTouchHelper.attachToRecyclerView(recyclerView)

        val closeButton = view.findViewById<Button>(R.id.btnOk)
        closeButton.setOnClickListener {
            // Segnaliamo al MappaFragment che deve ridisegnare tutto
            findNavController().popBackStack()
        }
    }
}
