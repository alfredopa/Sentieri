package com.apstudio.sentieri

import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceDataStore
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import com.apstudio.sentieri.db.PoiDB
import com.apstudio.sentieri.db.Sentieri
import com.apstudio.sentieri.db.SentieriDB
import com.apstudio.sentieri.db.SentieriRepo
import com.apstudio.sentieri.db.Track
import com.apstudio.sentieri.sync.SecureTokenManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.federicomatera.agpxp.GpxParser
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class Preferenze : PreferenceFragmentCompat() {
    private lateinit var preferenze: SharedPreferences
    private lateinit var sensorManager: SensorManager

    private val gpxFilesImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri>? ->
        if (!uris.isNullOrEmpty()) {
            importaUrisGpxNelDb(uris)
        }
    }

    private val gpxFolderImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            importaCartellaGpxNelDb(treeUri)
        }
    }

    private val viewModel: SentieriViewModel by activityViewModels {
        val application = requireActivity().application
        val database = SentieriDB.getInstance(application)
        val repository = SentieriRepo(
            sentieriDao = database.sentieriDao(),
            trackDao = database.trackDao(),
            poiDao = database.poiDao(),
            fotoPoiDao = database.fotoPoiDao()
        )
        SentieriFactory(repository, application)
    }

    private var downloadDialog: AlertDialog? = null
    private var progressBar: ProgressBar? = null
    private var progressText: TextView? = null
    private var progressMessage: TextView? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        preferenze = PreferenceManager.getDefaultSharedPreferences(requireContext())

        sensorManager = requireActivity().getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val hasPressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
        preferenze.edit { putBoolean("haBaro", hasPressureSensor) }
        if (hasPressureSensor && !preferenze.contains("setBaro")) {
            preferenze.edit { putBoolean("setBaro", true) }
        }

        setPreferencesFromResource(R.xml.preferenze, rootKey)

        val themePreference = findPreference<ListPreference>("seleziona_tema_mapsforge")
        themePreference?.let { populateThemePreference(it) }

        val ftpButton: Preference? = findPreference("download_ftp_button")
        ftpButton?.setOnPreferenceClickListener {
            avviaDownloadMappeConControlloRete()
            true
        }

        val importGpxButton: Preference? = findPreference("importa_gpx_button")
        importGpxButton?.setOnPreferenceClickListener {
            mostraDialogoSceltaImportGpx()
            true
        }

        val ebikeButton: Preference? = findPreference("connessione_ebike")
        ebikeButton?.setOnPreferenceClickListener {
            showEbikeScanDialog()
            true
        }

        val hrButton: Preference? = findPreference("connessione_hr")
        hrButton?.setOnPreferenceClickListener {
            showHrScanDialog()
            true
        }

        val urlPref = findPreference<EditTextPreference>("nas_server_url")
        urlPref?.summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()

        val tokenPref = findPreference<EditTextPreference>("nas_auth_token")
        tokenPref?.preferenceDataStore = object : PreferenceDataStore() {
            override fun putString(key: String, value: String?) {
                SecureTokenManager.saveToken(requireContext(), value)
            }

            override fun getString(key: String, defValue: String?): String? {
                return SecureTokenManager.getToken(requireContext())
            }
        }
        tokenPref?.summaryProvider = Preference.SummaryProvider<EditTextPreference> { pref ->
            val text = pref.text
            if (text.isNullOrEmpty()) "Nessun token impostato" else "Token configurato (lunghezza ${text.length})"
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observeDownloadStatus()
        observeFtpFileList()
        observeBtStatus()
        observeHrStatus()
    }

    override fun onResume() {
        super.onResume()
        // Controllo di sicurezza al risveglio: se il download è finito nel frattempo, chiudi il dialogo
        if (viewModel.isDownloading.value == false && downloadDialog != null) {
            //Log.d("Preferenze", "Chiusura dialogo residuo in onResume")
            downloadDialog?.dismiss()
            downloadDialog = null
            progressBar = null
            progressText = null
        }
    }

    private fun populateThemePreference(preference: ListPreference) {
        val entries = mutableListOf<CharSequence>()
        val entryValues = mutableListOf<CharSequence>()
        entries.add("Default (OsmaRender)")
        entryValues.add("OSMARENDER")

        @Suppress("DEPRECATION")
        val mediaDirs = requireContext().externalMediaDirs
        if (mediaDirs.isNotEmpty()) {
            val themeBaseDir = File(mediaDirs[0], "Mappe")
            if (themeBaseDir.exists() && themeBaseDir.isDirectory) {
                themeBaseDir.listFiles { dir, name -> File(dir, name).isDirectory }?.forEach { themeFolder ->
                    val themeFiles = themeFolder.listFiles { _, name -> name.endsWith(".xml", ignoreCase = true) }
                    if (!themeFiles.isNullOrEmpty()) {
                        themeFiles.forEach { themeFile ->
                            entries.add("${themeFolder.name} / ${themeFile.nameWithoutExtension}")
                            entryValues.add(themeFile.absolutePath)
                        }
                    }
                }
            }
        }
        preference.entries = entries.toTypedArray()
        preference.entryValues = entryValues.toTypedArray()
    }

    private fun observeDownloadStatus() {
        // Osserva se il download è in corso
        viewModel.isDownloading.observe(viewLifecycleOwner) { isDownloading ->
            if (isDownloading == true) {
                if (downloadDialog == null) showDownloadDialog()
            } else {
                downloadDialog?.dismiss()
                downloadDialog = null
                progressBar = null
                progressText = null
                progressMessage = null
            }
        }

        // Osserva il nome del file
        viewModel.downloadFileName.observe(viewLifecycleOwner) { fileName ->
            if (downloadDialog?.isShowing == true) {
                if (progressMessage == null) {
                    progressMessage = downloadDialog?.findViewById(R.id.download_message)
                }
                progressMessage?.text = "Download in corso: $fileName"
            }
        }

        // Osserva il progresso
        viewModel.downloadProgress.observe(viewLifecycleOwner) { progress ->
            //Log.d("Preferenze", "Observer progresso: $progress")
            if (downloadDialog?.isShowing == true) {
                if (progressBar == null || progressText == null) {
                    progressBar = downloadDialog?.findViewById(R.id.download_progress_bar)
                    progressText = downloadDialog?.findViewById(R.id.download_progress_text)
                }
                
                if (progress != null && progress >= 0) {
                    progressBar?.isIndeterminate = false
                    progressBar?.setProgress(progress, true)
                    progressText?.text = "$progress%"
                } else if (progress == -2) {
                    progressBar?.isIndeterminate = true
                    progressText?.text = "Decompressione files..."
                    progressMessage?.text = "Attendere: scompattamento in corso..."
                } else {
                    progressBar?.isIndeterminate = true
                    progressText?.text = "Download..."
                }
            }
        }

        // Osserva i messaggi finali
        viewModel.ftpDownloadStatus.observe(viewLifecycleOwner) { event ->
            event.getContentIfNotHandled()?.let { message ->
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun observeFtpFileList() {
        viewModel.ftpFileList.observe(viewLifecycleOwner) { event ->
            event.getContentIfNotHandled()?.let { fileList ->
                if (fileList.isNotEmpty()) {
                    mostraDialogoLista(requireContext(), fileList)
                }
            }
        }
    }

    private fun showDownloadDialog() {
        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_download_progress, null)
        progressBar = dialogView.findViewById(R.id.download_progress_bar)
        progressText = dialogView.findViewById(R.id.download_progress_text)
        progressMessage = dialogView.findViewById(R.id.download_message)

        downloadDialog = AlertDialog.Builder(requireContext())
            .setTitle("Download Mappa")
            .setView(dialogView)
            .setCancelable(false)
            .create()

        downloadDialog?.show()
    }

    private fun avviaDownloadMappeConControlloRete() {
        if (!NetworkUtils.isNetworkAvailable(requireContext())) {
            Toast.makeText(
                requireContext(),
                "Nessuna connessione di rete disponibile per scaricare le mappe.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Se connesso su rete cellulare (non Wi-Fi/Ethernet), avvisa l'utente della dimensione dei file
        if (!NetworkUtils.isWifiConnected(requireContext())) {
            AlertDialog.Builder(requireContext(), R.style.AlertDialogCustom)
                .setTitle("Rete Dati Cellulare")
                .setMessage("Sei connesso tramite rete dati cellulare. I file delle mappe possono essere molto pesanti.\n\nÈ consigliabile procedere con una connessione Wi-Fi. Vuoi continuare comunque?")
                .setPositiveButton("Continua") { _, _ ->
                    viewModel.listDirectory()
                }
                .setNegativeButton("Annulla", null)
                .show()
        } else {
            // Connesso via Wi-Fi o Ethernet: procedi direttamente
            viewModel.listDirectory()
        }
    }

    fun mostraDialogoLista(context: Context, elementi: List<String>) {
        val builder = AlertDialog.Builder(context)
        builder.setTitle("Seleziona file")
        builder.setItems(elementi.toTypedArray()) { dialog, quale ->
            val scelta = elementi[quale]
            // Verifica di nuovo la rete prima di avviare il download effettivo del file
            if (!NetworkUtils.isNetworkAvailable(context)) {
                Toast.makeText(context, "Connessione internet persa. Impossibile scaricare.", Toast.LENGTH_SHORT).show()
                return@setItems
            }
            if (!NetworkUtils.isWifiConnected(context)) {
                AlertDialog.Builder(context, R.style.AlertDialogCustom)
                    .setTitle("Conferma Download")
                    .setMessage("Download del file '$scelta' tramite rete dati cellulare. Vuoi procedere?")
                    .setPositiveButton("Scarica") { _, _ ->
                        viewModel.downloadFileFromFtp(scelta)
                        dialog.dismiss()
                    }
                    .setNegativeButton("Annulla", null)
                    .show()
            } else {
                viewModel.downloadFileFromFtp(scelta)
                dialog.dismiss()
            }
        }
        builder.create().show()
    }

    private var ebikeScanDialog: AlertDialog? = null

    private fun showEbikeScanDialog() {
        viewModel.startBtDiscovery()
        
        val builder = AlertDialog.Builder(requireContext())
        builder.setTitle("Scansione E-bike...")
        
        // Inizialmente vuoto o con i dispositivi già noti
        val deviceNames = viewModel.btDevices.value?.map { "${it.name ?: "Unknown"} (${it.address})" }?.toTypedArray() ?: arrayOf()
        
        builder.setItems(deviceNames) { _, which ->
            val selectedDevice = viewModel.btDevices.value?.get(which)
            selectedDevice?.let { 
                viewModel.connectToBtDevice(it)
            }
            viewModel.stopBtDiscovery()
        }
        
        builder.setNegativeButton("Annulla") { dialog, _ ->
            viewModel.stopBtDiscovery()
            dialog.dismiss()
        }
        
        ebikeScanDialog = builder.create()
        ebikeScanDialog?.show()
        
        // Osserva i cambiamenti nella lista dei dispositivi e aggiorna il dialogo se possibile
        viewModel.btDevices.observe(viewLifecycleOwner) { devices ->
            if (ebikeScanDialog?.isShowing == true) {
                val listView = ebikeScanDialog?.listView
                if (listView != null) {
                    val adapter = ArrayAdapter(
                        requireContext(),
                        android.R.layout.simple_list_item_1,
                        devices.map { "${it.name ?: "Unknown"} (${it.address})" }.toTypedArray()
                    )
                    listView.adapter = adapter
                    listView.setOnItemClickListener { _, _, position, _ ->
                        val selectedDevice = devices[position]
                        viewModel.connectToBtDevice(selectedDevice)
                        viewModel.stopBtDiscovery()
                        ebikeScanDialog?.dismiss()
                    }
                }
            }
        }
    }

    private fun observeBtStatus() {
        viewModel.btStatus.observe(viewLifecycleOwner) { status ->
            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            if (prefs.getBoolean("mostra_dati_ebike", true)) {
                Toast.makeText(requireContext(), status, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private var hrScanDialog: AlertDialog? = null

    private fun showHrScanDialog() {
        viewModel.startHrDiscovery()

        val builder = AlertDialog.Builder(requireContext())
        builder.setTitle("Scansione Fascia Cardio...")

        val deviceNames = viewModel.hrDevices.value?.map { "${it.name ?: "Fascia Cardio"} (${it.address})" }?.toTypedArray() ?: arrayOf()

        builder.setItems(deviceNames) { _, which ->
            val selectedDevice = viewModel.hrDevices.value?.get(which)
            selectedDevice?.let {
                viewModel.connectToHrDevice(it)
            }
            viewModel.stopHrDiscovery()
        }

        builder.setNegativeButton("Annulla") { dialog, _ ->
            viewModel.stopHrDiscovery()
            dialog.dismiss()
        }

        hrScanDialog = builder.create()
        hrScanDialog?.show()

        viewModel.hrDevices.observe(viewLifecycleOwner) { devices ->
            if (hrScanDialog?.isShowing == true) {
                val listView = hrScanDialog?.listView
                if (listView != null) {
                    val adapter = ArrayAdapter(
                        requireContext(),
                        android.R.layout.simple_list_item_1,
                        devices.map { "${it.name ?: "Fascia Cardio"} (${it.address})" }.toTypedArray()
                    )
                    listView.adapter = adapter
                    listView.setOnItemClickListener { _, _, position, _ ->
                        val selectedDevice = devices[position]
                        viewModel.connectToHrDevice(selectedDevice)
                        viewModel.stopHrDiscovery()
                        hrScanDialog?.dismiss()
                    }
                }
            }
        }
    }

    private fun observeHrStatus() {
        viewModel.hrStatus.observe(viewLifecycleOwner) { status ->
            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            if (prefs.getBoolean("abilita_fascia_cardio", false)) {
                Toast.makeText(requireContext(), status, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun mostraDialogoSceltaImportGpx() {
        val opzioni = arrayOf("Seleziona uno o più file GPX", "Seleziona una cartella di file GPX")
        AlertDialog.Builder(requireContext())
            .setTitle("Importa Tracce GPX nel Database")
            .setItems(opzioni) { _, quale ->
                when (quale) {
                    0 -> gpxFilesImportLauncher.launch(arrayOf("application/gpx+xml", "text/xml", "*/*"))
                    1 -> gpxFolderImportLauncher.launch(null)
                }
            }
            .setNegativeButton("Annulla", null)
            .show()
    }

    private fun importaCartellaGpxNelDb(treeUri: Uri) {
        val dir = DocumentFile.fromTreeUri(requireContext(), treeUri) ?: return
        val gpxFiles = mutableListOf<Uri>()

        fun scansioneRicorsiva(document: DocumentFile) {
            if (document.isDirectory) {
                document.listFiles().forEach { child -> scansioneRicorsiva(child) }
            } else if (document.isFile && (document.name?.endsWith(".gpx", ignoreCase = true) == true || document.type == "application/gpx+xml")) {
                gpxFiles.add(document.uri)
            }
        }

        scansioneRicorsiva(dir)

        if (gpxFiles.isEmpty()) {
            Toast.makeText(requireContext(), "Nessun file .gpx trovato nella cartella selezionata.", Toast.LENGTH_LONG).show()
        } else {
            importaUrisGpxNelDb(gpxFiles)
        }
    }

    private fun importaUrisGpxNelDb(uris: List<Uri>) {
        if (uris.isEmpty()) return

        val dialogView = LayoutInflater.from(requireContext()).inflate(R.layout.dialog_download_progress, null)
        val progressBar = dialogView.findViewById<ProgressBar>(R.id.download_progress_bar)
        val progressText = dialogView.findViewById<TextView>(R.id.download_progress_text)
        val progressMessage = dialogView.findViewById<TextView>(R.id.download_message)

        progressMessage.text = "Importazione tracce GPX nel database..."
        progressBar.isIndeterminate = false
        progressBar.max = uris.size
        progressBar.progress = 0

        val importDialog = AlertDialog.Builder(requireContext())
            .setTitle("Importazione GPX nel Database")
            .setView(dialogView)
            .setCancelable(false)
            .create()

        importDialog.show()

        lifecycleScope.launch(Dispatchers.IO) {
            var importatiCount = 0
            var erroreCount = 0

            val database = SentieriDB.getInstance(requireContext().applicationContext)
            val parser = GpxParser()

            uris.forEachIndexed { index, uri ->
                try {
                    val fileName = MapUtils.getFileNameFromUri(requireContext(), uri)
                    withContext(Dispatchers.Main) {
                        progressMessage.text = "Lettura e verifica ($fileName): ${index + 1}/${uris.size}"
                        progressText.text = "${((index + 1) * 100) / uris.size}%"
                        progressBar.progress = index + 1
                    }

                    val inputStream = requireContext().contentResolver.openInputStream(uri)
                    if (inputStream != null) {
                        val gpx = inputStream.use { parser.parse(it) }

                        val trackPointsList = mutableListOf<org.osmdroid.util.GeoPoint>()
                        gpx?.tracks?.firstOrNull()?.trackPoints?.forEach { tp ->
                            trackPointsList.add(org.osmdroid.util.GeoPoint(tp.latitude, tp.longitude, tp.elevation ?: 0.0))
                        }

                        val waypoints = gpx?.wayPoints ?: emptyList()

                        if (trackPointsList.size >= 2 || waypoints.isNotEmpty()) {
                            val cacheStats = MapUtils.generaCacheStatistiche(trackPointsList)
                            val dist = cacheStats.first.lastOrNull()?.toFloat() ?: 0f
                            val asc = cacheStats.second.lastOrNull()?.toInt() ?: 0
                            val disc = -(cacheStats.third.lastOrNull()?.toInt() ?: 0)

                            val trackName = fileName.removeSuffix(".gpx").removeSuffix(".GPX").ifBlank { "Traccia GPX" }
                            val trackUuid = UUID.randomUUID().toString()
                            val sdfUtc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                                timeZone = java.util.TimeZone.getTimeZone("UTC")
                            }
                            val dataOraStr = sdfUtc.format(Date())

                            val sentieroEntity = Sentieri(
                                nome = trackName,
                                descrizione = "Importato da GPX ($fileName)",
                                lunghezza = dist.toDouble(),
                                dislivello = asc,
                                discesa = disc,
                                HrMed = 0,
                                HrMax = 0,
                                DataOra = dataOraStr,
                                TempMedia = 0.0,
                                TempMax = 0.0,
                                TempMin = 0.0,
                                DataFine = dataOraStr,
                                TempoTot = 0.0,
                                TempoInMov = 0.0,
                                MediaVel = 0.0,
                                uuid = trackUuid,
                                lastUpdate = System.currentTimeMillis()
                            )

                            val newIdLong = database.sentieriDao().insertDB(sentieroEntity)
                            val newId = newIdLong.toInt()

                            val trackEntities = trackPointsList.map { pt ->
                                Track(
                                    Trackid = newId,
                                    Latit = pt.latitude.toFloat(),
                                    Longit = pt.longitude.toFloat(),
                                    Ele = pt.altitude.toFloat(),
                                    Ora = dataOraStr,
                                    trackUuid = trackUuid
                                )
                            }
                            if (trackEntities.isNotEmpty()) {
                                database.trackDao().insertAll(trackEntities)
                            }

                            val poiEntities = waypoints.map { wp ->
                                PoiDB(
                                    Trackid = newId,
                                    Latit = wp.latitude,
                                    Longit = wp.longitude,
                                    Ele = wp.elevation ?: 0.0,
                                    NomePOI = wp.name ?: "Waypoint",
                                    DescrPOI = wp.name ?: "Waypoint",
                                    UriPath = "",
                                    Time = dataOraStr,
                                    uuid = UUID.randomUUID().toString(),
                                    trackUuid = trackUuid,
                                    lastUpdate = System.currentTimeMillis()
                                )
                            }
                            if (poiEntities.isNotEmpty()) {
                                poiEntities.forEach { database.poiDao().insertDB(it) }
                            }

                            importatiCount++
                        } else {
                            erroreCount++
                        }
                    } else {
                        erroreCount++
                    }
                } catch (e: Exception) {
                    Log.e("Preferenze", "Errore importazione GPX uri=$uri", e)
                    erroreCount++
                }
            }

            withContext(Dispatchers.Main) {
                importDialog.dismiss()
                val msg = "Importazione completata: $importatiCount tracce salvate nel database ROOM" +
                        if (erroreCount > 0) " ($erroreCount file ignorati o non validi)." else "."
                Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
            }
        }
    }
}
