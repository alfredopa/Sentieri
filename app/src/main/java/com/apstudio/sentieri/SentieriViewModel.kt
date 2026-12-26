package com.apstudio.sentieri

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.asLiveData
import androidx.lifecycle.liveData
import androidx.lifecycle.map
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import com.apstudio.sentieri.db.FotoPoi
import com.apstudio.sentieri.db.GpxNavigationManager
import com.apstudio.sentieri.db.LayerItem
import com.apstudio.sentieri.db.LocationRepository
import com.apstudio.sentieri.db.LocationRepository.clearTrack
import com.apstudio.sentieri.db.PoiDB
import com.apstudio.sentieri.db.Sentieri
import com.apstudio.sentieri.db.SentieriRepo
import com.apstudio.sentieri.db.TopoMarkerData
import com.apstudio.sentieri.db.Track
import com.apstudio.sentieri.db.TurnInstruction
import com.apstudio.sentieri.layer.Event
import com.apstudio.sentieri.layer.placeholder.PlaceholderContent
import com.apstudio.sentieri.sync.DownloadService
import com.apstudio.sentieri.sync.DownloadService.ServerConfig
import com.apstudio.sentieri.sync.SecureTokenManager
import com.apstudio.sentieri.sync.SyncManager
import com.example.levo_sdk.domain.model.BtDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.federicomatera.agpxp.models.WayPoint
import org.json.JSONObject
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Polyline
import java.net.HttpURLConnection
import java.net.URL

class SentieriViewModel(private val repository: SentieriRepo, application: Application) :
    AndroidViewModel(application) {

    // Bluetooth LiveData (ora osservano il LocationRepository)
    val btDevices = LocationRepository.btDevices
    val isConnected = LocationRepository.btIsConnected
    val ebikeMessage = LocationRepository.ebikeMessage
    val btStatus = LocationRepository.btStatus

    var recTraccia: SafeFolderOverlay = SafeFolderOverlay()
    var topoLayer: SafeFolderOverlay = SafeFolderOverlay()
    var puntiDaSeguire: MutableList<GeoPoint> = mutableListOf()
    var titoloTracciaDaSeguire = ""

    val puntiGPS = LocationRepository.puntiGPS
    var wayPoint: MutableList<WayPoint> = mutableListOf()
    var poiDBList: MutableList<PoiDB> = mutableListOf()
    var fotoInPoiDB: MutableList<Uri> = mutableListOf()
    var fotoList: MutableList<Uri> = mutableListOf()
    var currentPhotosList: List<Uri> = emptyList()
    var layerItems: MutableList<LayerItem> = mutableListOf()
    var geoPuntiPercorso: MutableList<GeoPoint> = mutableListOf()
    var toponimiSelezionati: MutableList<TopoMarkerData> = mutableListOf()
    var toponimiSearchQuery: String? = null
    var toponimiSearchResults: List<PlaceholderContent.PlaceholderItem>? = null
    var alertFuoriTraccia = true
    private val _tracciaDaSeguire = MutableLiveData<String?>()
    var lastClosestIndex = -1
    var tracciaDaSeguire: String
        get() = _tracciaDaSeguire.value ?: ""
        set(value) {
            if (tracciaDaSeguire != value) {
                _tracciaDaSeguire.value = value
                lastClosestIndex = -1 // Reset dell'indice quando cambia traccia
            }
        }
    val tracciaDaSeguireLiveData: LiveData<String> = _tracciaDaSeguire.map { it ?: "" }
    var poi: GeoPoint = GeoPoint(0.0, 0.0, 0.0)
    var mapRotation: Float = 0f
    var bloccaMappa: Boolean
        get() {
            val prefs = PreferenceManager.getDefaultSharedPreferences(getApplication())
            return prefs.getBoolean("map_locked_state", false)
        }
        set(value) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(getApplication())
            prefs.edit { putBoolean("map_locked_state", value) }
        }
    var connessione = false
    var menuMap = 0
    var uriMappa: Uri = Uri.EMPTY

    var isRecording: Boolean
        get() = LocationRepository.isRecording
        set(value) {
            LocationRepository.isRecording = value
        }

    var isFixed: Boolean
        get() = LocationRepository.isFixed
        set(value) {
            LocationRepository.isFixed = value
        }

    var ricerca: String = ""
    private val _isCalendarMode = MutableLiveData(false)
    val isCalendarMode: LiveData<Boolean> = _isCalendarMode.map { it ?: false }
    fun setCalendarMode(value: Boolean) { _isCalendarMode.value = value }

    var selectedDate: String? = null
    var ultPosizione: GeoPoint = GeoPoint(40.16, 9.07)
    var ultZoom = 10
    var sincronizza = false

    fun persistMapState() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(getApplication())
        prefs.edit {
            putFloat("ultLat", ultPosizione.latitude.toFloat())
            putFloat("ultLon", ultPosizione.longitude.toFloat())
            putInt("ultZoom", ultZoom)
        }
    }

    private fun restoreMapState() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(getApplication())
        val lat = prefs.getFloat("ultLat", ultPosizione.latitude.toFloat()).toDouble()
        val lon = prefs.getFloat("ultLon", ultPosizione.longitude.toFloat()).toDouble()
        ultPosizione = GeoPoint(lat, lon)
        ultZoom = prefs.getInt("ultZoom", 11)
    }

    val distanzaMetri: LiveData<Int> = LocationRepository.distanzaMetri
    val dislivPiu: LiveData<Double> = LocationRepository.dislivPiu
    val dislivMeno: LiveData<Double> = LocationRepository.dislivMeno
    val quota: LiveData<Int> = LocationRepository.quota
    val pendenza: LiveData<Int> = LocationRepository.pendenza
    val velocita: LiveData<Int> = LocationRepository.velocitaKmh
    val secondiMovimento: LiveData<Long> = LocationRepository.secondiMovimentoLiveData
    val isCalibrato: LiveData<Boolean> = LocationRepository.isCalibrato
    val locationData: LiveData<LocationData> = LocationRepository.location.map {
        LocationData(GeoPoint(it.latitude, it.longitude, it.altitude), it.bearing)
    }

    // Bluetooth Methods (tramite Service)
    fun startBtDiscovery() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_START_SCAN
        }
        getApplication<Application>().startService(intent)
    }

    fun stopBtDiscovery() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_STOP_SCAN
        }
        getApplication<Application>().startService(intent)
    }

    fun connectToBtDevice(device: BtDevice) {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_CONNECT
            putExtra(LocationService.EXTRA_DEVICE_ADDRESS, device.address)
            putExtra(LocationService.EXTRA_DEVICE_NAME, device.name)
        }
        getApplication<Application>().startService(intent)
        
        // Salva l'indirizzo per riconnessione automatica
        PreferenceManager.getDefaultSharedPreferences(getApplication()).edit {
            putString("connessione_ebike", device.address)
        }
    }

    fun disconnectBt() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_DISCONNECT
        }
        getApplication<Application>().startService(intent)
    }

    val heartRate: LiveData<Int> = LocationRepository.heartRate
    val hrStatus: LiveData<String> = LocationRepository.hrStatus
    val hrDevices: LiveData<List<BtDevice>> = LocationRepository.hrDevices

    fun startHrDiscovery() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_START_HR_SCAN
        }
        getApplication<Application>().startService(intent)
    }

    fun stopHrDiscovery() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_STOP_HR_SCAN
        }
        getApplication<Application>().startService(intent)
    }

    fun connectToHrDevice(device: BtDevice) {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_CONNECT_HR
            putExtra(LocationService.EXTRA_DEVICE_ADDRESS, device.address)
            putExtra(LocationService.EXTRA_DEVICE_NAME, device.name)
        }
        getApplication<Application>().startService(intent)

        // Salva l'indirizzo per riconnessione automatica della fascia cardio
        PreferenceManager.getDefaultSharedPreferences(getApplication()).edit {
            putString("connessione_hr", device.address)
        }
    }

    fun disconnectHr() {
        val intent = Intent(getApplication(), LocationService::class.java).apply {
            action = LocationService.ACTION_DISCONNECT_HR
        }
        getApplication<Application>().startService(intent)
    }

    fun autoConnectEbike() {
        // La riconnessione automatica è ora gestita dal LocationService
        // basandosi sulle preferenze. Chiamiamo comunque il service per sicurezza
        // nel caso non fosse già in esecuzione o per forzare un check.
        val intent = Intent(getApplication(), LocationService::class.java)
        getApplication<Application>().startService(intent)
    }

    init {
        LocationRepository.restoreSessionState(application)
        restoreMapState()
    }

    // values displayed in the dashboard
    var oraInizio: Long
        get() = LocationRepository.oraInizio
        set(value) { LocationRepository.oraInizio = value }

    var trackPuntiCompleti: MutableList<Track> = mutableListOf()
    val tempoTrascorso: LiveData<String> = LocationRepository.tempoTrascorso
    
    val elapsedTime: Long
        get() = if (oraInizio > 0) System.currentTimeMillis() - oraInizio else 0L

    private val _isAllarmeAttivo = MutableLiveData(true)
    val isAllarmeAttivo: LiveData<Boolean> = _isAllarmeAttivo

    // in Scheda per visualizzare pendenza oppure quota
    var mostraPendenza = true
    var coloriPuntiDaSeguire: List<Float>? = null

    // valori di riferimento della traccia da seguire
    var trackDistanza = 0f
    var trackAscesa = 0
    var trackDiscesa = 0

    // valori per barometro
    var haBaro = false
    var setBaro = false

    var bottomState = 0

    private val _ftpDownloadStatus = MutableLiveData<Event<String>>()
    val ftpDownloadStatus: LiveData<Event<String>> = _ftpDownloadStatus

    private val _syncStatus = MutableLiveData("In attesa...")
    val syncStatus: LiveData<String> = _syncStatus

    private val _syncDetails = MutableLiveData("")
    val syncDetails: LiveData<String> = _syncDetails

    private val _isSyncing = MutableLiveData(false)
    val isSyncing: LiveData<Boolean> = _isSyncing

    private val syncManager = SyncManager(
        application,
        repository.sentieriDao,
        repository.trackDao,
        repository.poiDao,
        repository.fotoPoiDao
    )

    fun syncWithNas() {
        viewModelScope.launch {
            _isSyncing.value = true
            _syncStatus.value = "Avvio sincronizzazione..."
            _syncDetails.value = ""
            
            val result = syncManager.sync { progress ->
                val currentDetails = _syncDetails.value ?: ""
                _syncDetails.postValue(if (currentDetails.isEmpty()) progress else "$currentDetails\n$progress")
                _syncStatus.postValue(progress.lines().firstOrNull() ?: progress)
            }
            
            result.onSuccess {
                _syncStatus.value = "Sincronizzazione completata con successo"
            }.onFailure { e ->
                _syncStatus.value = "Errore: ${e.message}"
            }
            
            _isSyncing.value = false
        }
    }

    fun scaricaDatabaseCompleto() {
        viewModelScope.launch {
            _isSyncing.value = true
            _syncStatus.value = "Download intero database..."
            _syncDetails.value = ""

            val result = syncManager.scaricaDatabaseCompleto { progress ->
                val currentDetails = _syncDetails.value ?: ""
                _syncDetails.postValue(if (currentDetails.isEmpty()) progress else "$currentDetails\n$progress")
                _syncStatus.postValue(progress.lines().firstOrNull() ?: progress)
            }

            result.onSuccess {
                _syncStatus.value = "Download database completato con successo"
            }.onFailure { e ->
                _syncStatus.value = "Errore: ${e.message}"
            }

            _isSyncing.value = false
        }
    }

    private val _isDownloading = MutableLiveData(false)
    val isDownloading: LiveData<Boolean> = _isDownloading.map { it ?: false }

    private val _downloadProgress = MutableLiveData(0)
    val downloadProgress: LiveData<Int> = _downloadProgress.map { it ?: 0 }

    private val _downloadFileName = MutableLiveData<String>()
    val downloadFileName: LiveData<String> = _downloadFileName

    private val _ftpFileList = MutableLiveData<Event<List<String>>>()
    val ftpFileList: LiveData<Event<List<String>>> = _ftpFileList

    private val _mapInvalidateRequest = MutableLiveData<Event<Unit>>()
    val mapInvalidateRequest: LiveData<Event<Unit>> = _mapInvalidateRequest

    private val _importFileRequest = MutableLiveData<Event<Uri>>()
    val importFileRequest: LiveData<Event<Uri>> = _importFileRequest

    private val _searchResults = MutableLiveData<List<Sentieri>?>(null)
    val searchResults: LiveData<List<Sentieri>?> = _searchResults

    private val _isSearchingArea = MutableLiveData(false)
    val isSearchingArea: LiveData<Boolean> = _isSearchingArea

    fun setSearchMode(active: Boolean) {
        _isSearchingArea.value = active
        if (active) {
            _searchResults.value = null // Reset per la nuova ricerca
        }
    }

    fun searchInArea(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double) {
        //Log.d("SentieriViewModel", "searchInArea: $minLat, $maxLat, $minLon, $maxLon")
        viewModelScope.launch(Dispatchers.IO) {
            val results = repository.cercaInArea(minLat, maxLat, minLon, maxLon)
            //Log.d("SentieriViewModel", "Trovati ${results.size} risultati")
            _searchResults.postValue(results)
        }
    }

    fun clearSearchResults() {
        _searchResults.value = null
    }

    fun importFile(uri: Uri) {
        _importFileRequest.value = Event(uri)
    }

    /**
     * Pulisce le liste temporanee di POI e Foto.
     * Da usare prima di caricare una nuova traccia sulla mappa per evitare duplicati.
     */
    fun clearTemporaryPoiData() {
        fotoList.clear()
        poiDBList.clear()
        fotoInPoiDB.clear()
    }

    // LiveData for remaining values
    private val _remainingDist = MutableLiveData(0f)
    val remainingDist: LiveData<Float> = _remainingDist
    private val _remainingDPiu = MutableLiveData(0.0)
    val remainingDPiu: LiveData<Double> = _remainingDPiu
    private val _remainingDMeno = MutableLiveData(0.0)
    val remainingDMeno: LiveData<Double> = _remainingDMeno

    private val _distanceFromTrack = MutableLiveData(0.0)
    val distanceFromTrack: LiveData<Double> = _distanceFromTrack

    private val _nextTurn = MutableLiveData<TurnInstruction?>(null)
    val nextTurn: LiveData<TurnInstruction?> = _nextTurn

    private val _distToNextTurn = MutableLiveData(0.0)
    val distToNextTurn: LiveData<Double> = _distToNextTurn

    private val _brouterTurnInstructions = MutableLiveData<List<TurnInstruction>>(emptyList())
    val navigationManager = GpxNavigationManager()

    fun setBRouterInstructions(instructions: List<TurnInstruction>) {
        _brouterTurnInstructions.postValue(instructions)
        navigationManager.setInstructions(instructions)
    }

    /**
     * Calcola i valori rimanenti (distanza, ascesa, discesa) basandosi sulla posizione attuale
     * e sulla traccia che si sta seguendo.
     * Utilizza un meccanismo di stabilità per evitare salti improvvisi nei valori.
     */
    fun calculateRemainingStats(currentLocation: GeoPoint) {
        val tracciaNome = tracciaDaSeguire
        if (tracciaNome.isEmpty()) {
            _remainingDist.postValue(0f)
            _remainingDPiu.postValue(0.0)
            _remainingDMeno.postValue(0.0)
            lastClosestIndex = -1
            _nextTurn.postValue(null)
            _distToNextTurn.postValue(0.0)
            return
        }

        val layerItem = layerItems.find { it.nome == tracciaNome } ?: return
        val points = layerItem.punti
        if (points.isEmpty()) return

        // Eseguiamo il calcolo in background per non bloccare la UI
        viewModelScope.launch(Dispatchers.Default) {
            var closestIndex = -1
            var minDistance = Double.MAX_VALUE

            // 1. DETERMINAZIONE DELL'INDICE PIÙ VICINO SULLA TRACCIA
            if (lastClosestIndex != -1) {
                val searchWindowBack = 30
                val searchWindowForward = 100
                val startSearch = maxOf(0, lastClosestIndex - searchWindowBack)
                val endSearch = minOf(points.size - 1, lastClosestIndex + searchWindowForward)

                for (i in startSearch..endSearch) {
                    val dist = currentLocation.distanceToAsDouble(points[i])
                    if (dist < minDistance) {
                        minDistance = dist
                        closestIndex = i
                    }
                }
            }

            val isLoopTrack = points.size > 2 && points.first().distanceToAsDouble(points.last()) < 50.0

            // Se la posizione precedente non era impostata o la distanza nella finestra supera 50m,
            // cerca il punto più vicino su tutta la traccia per evitare falsi allarmi o stalli.
            if (lastClosestIndex == -1 || minDistance > 50.0) {
                var globalMinDistance = Double.MAX_VALUE
                val distances = DoubleArray(points.size)

                for (i in points.indices) {
                    val dist = currentLocation.distanceToAsDouble(points[i])
                    distances[i] = dist
                    if (dist < globalMinDistance) {
                        globalMinDistance = dist
                    }
                }

                // Trova tutti i candidati entro una tolleranza dal minimo (es. entro 15 metri)
                val tolerance = 15.0
                val candidateIndices = mutableListOf<Int>()
                for (i in points.indices) {
                    // Per i percorsi ad anello: se l'utente è nella prima metà del percorso,
                    // escludi i punti dell'ultimo 15% per evitare l'aggancio prematuro alla fine del percorso
                    if (isLoopTrack && lastClosestIndex != -1 && lastClosestIndex < points.size / 2 && i > (points.size * 0.85).toInt()) {
                        continue
                    }
                    if (distances[i] <= globalMinDistance + tolerance) {
                        candidateIndices.add(i)
                    }
                }

                if (candidateIndices.isNotEmpty()) {
                    // Se lastClosestIndex == -1 (inizio navigazione su anello), preferisci l'indice più piccolo (il punto di partenza)
                    if (lastClosestIndex == -1) {
                        closestIndex = candidateIndices.first()
                    } else {
                        // Altrimenti scegli l'indice più vicino al lastClosestIndex tra i candidati validi
                        closestIndex = candidateIndices.minByOrNull { kotlin.math.abs(it - lastClosestIndex) } ?: candidateIndices.first()
                    }
                    minDistance = distances[closestIndex]
                }
            }

            if (closestIndex == -1) return@launch

            lastClosestIndex = closestIndex
            _distanceFromTrack.postValue(minDistance)

            // 2. CALCOLO VALORI RIMANENTI
            if (layerItem.distanzeCumulative.isEmpty() || layerItem.distanzeCumulative.size != points.size) {
                val cache = MapUtils.generaCacheStatistiche(points)
                layerItem.distanzeCumulative = cache.first
                layerItem.asceseCumulative = cache.second
                layerItem.disceseCumulative = cache.third
            }

            val totalDist = layerItem.distanzeCumulative.lastOrNull() ?: 0.0
            val currentDist = if (closestIndex < layerItem.distanzeCumulative.size) layerItem.distanzeCumulative[closestIndex] else 0.0
            val remDist = maxOf(0.0, totalDist - currentDist)

            val totalAsc = layerItem.asceseCumulative.lastOrNull() ?: 0.0
            val currentAsc = if (closestIndex < layerItem.asceseCumulative.size) layerItem.asceseCumulative[closestIndex] else 0.0
            val remDPiu = maxOf(0.0, totalAsc - currentAsc)

            val totalDesc = layerItem.disceseCumulative.lastOrNull() ?: 0.0
            val currentDesc = if (closestIndex < layerItem.disceseCumulative.size) layerItem.disceseCumulative[closestIndex] else 0.0
            val remDMeno = maxOf(0.0, totalDesc - currentDesc)

            _remainingDist.postValue(remDist.toFloat())
            _remainingDPiu.postValue(remDPiu)
            _remainingDMeno.postValue(remDMeno)

            // 3. CALCOLO PROSSIMA SVOLTA TRAMITE MACCHINA A STATI (GpxNavigationManager)
            val (nextTurnCandidate, distToNextTurnMeters) = navigationManager.onLocationUpdate(
                currentLocation,
                points,
                closestIndex,
                layerItem.distanzeCumulative
            )

            if (nextTurnCandidate != null) {
                _nextTurn.postValue(nextTurnCandidate)
                _distToNextTurn.postValue(distToNextTurnMeters)
            } else {
                _nextTurn.postValue(null)
                _distToNextTurn.postValue(0.0)
            }
        }
    }

    fun resetCruscotto() {
        clearTrack(getApplication())
        lastClosestIndex = -1
        navigationManager.clear()
        _brouterTurnInstructions.postValue(emptyList())
        _nextTurn.postValue(null)
        _distToNextTurn.postValue(0.0)
        _distanceFromTrack.postValue(0.0)
    }

    suspend fun getPointsForSentiero(id: Int): List<GeoPoint> {
        return withContext(Dispatchers.IO) {
            val puntiTracciaDalDb = repository.getPuntiTraccia(id)
            puntiTracciaDalDb.map {
                GeoPoint(it.Latit.toDouble(), it.Longit.toDouble(), it.Ele.toDouble())
            }
        }
    }

    suspend fun getPolylineForSentiero(id: Int): Polyline {
        return withContext(Dispatchers.IO) {
            val puntiTracciaDalDb = repository.getPuntiTraccia(id)
            val percorso = Polyline()
            puntiTracciaDalDb.forEach {
                percorso.addPoint(GeoPoint(it.Latit.toDouble(), it.Longit.toDouble(), it.Ele.toDouble()))
            }
            percorso
        }
    }

    // legge i punti della traccia dal DB Track
    suspend fun leggiTrack(id: Int, poiList: MutableList<PoiDB>): Polyline {
        return withContext(Dispatchers.IO) {
            val puntiTracciaDalDb = repository.getPuntiTraccia(id)
            val percorso = Polyline()
            val nuoviPunti = mutableListOf<GeoPoint>()

            withContext(Dispatchers.Main.immediate) {
                trackPuntiCompleti.clear()
                trackPuntiCompleti.addAll(puntiTracciaDalDb)
            }

            puntiTracciaDalDb.forEach {
                val punto = GeoPoint(it.Latit.toDouble(), it.Longit.toDouble(), it.Ele.toDouble())
                percorso.addPoint(punto)
                nuoviPunti.add(punto)
            }

            withContext(Dispatchers.Main.immediate) {
                geoPuntiPercorso.clear()
                geoPuntiPercorso.addAll(nuoviPunti)
            }

            poiList.clear()
            poiList.addAll(repository.getPuntiPoi(id))
            percorso
        }
    }

    fun getSavedSentieri() = liveData {
        repository.getTuttiSentieri().collect {
            emit(it)
        }
    }

    fun trovaSentiero(id: Int): LiveData<Sentieri?> {
        return repository.cercaId(id)
    }

    fun cercaNome(searchQuery: String): LiveData<List<Sentieri>> {
        return repository.cercaNome(searchQuery).asLiveData()
    }

    fun getSentieriPerData(dateQuery: String): LiveData<List<Sentieri>> {
        return repository.getSentieriPerData(dateQuery).asLiveData()
    }

    fun getGiorniConRegistrazioni(): LiveData<List<String>> {
        return repository.getGiorniConRegistrazioni().asLiveData()
    }

    suspend fun salvaSentiero(sentiero: Sentieri): Long {
        return repository.insertSentiero(sentiero)
    }

    fun cancellaSentiero(id: Int) {
        val context = getApplication<Application>()
        // Aggiungiamo Dispatchers.IO per spostare l'operazione fuori dal Main Thread
        viewModelScope.launch(Dispatchers.IO) {
            repository.cancellaSentieroCompleto(id, context)
        }
    }

    fun listaFotoId(id: Int): List<FotoPoi> {
        return repository.getFotoPoi(id)
    }

    fun toggleAllarmeState() {
        val newState = !(_isAllarmeAttivo.value ?: true)
        _isAllarmeAttivo.value = newState
        alertFuoriTraccia = newState
    }

    fun rinominaSentiero(idSentiero: Int, nuovoNome: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.rinominaSentiero(idSentiero, nuovoNome)
        }
    }

    enum class ChartType { ALTITUDE, EBIKE, HEART_RATE }
    enum class TelemetrySeries { BATTERY, ASSIST, POWER, CADENCE, HR, ALTITUDE }

    suspend fun preparaDatiGraficoTelemetry(type: ChartType, series: List<TelemetrySeries> = emptyList()): Map<TelemetrySeries, List<com.github.mikephil.charting.data.Entry>> {
        return withContext(Dispatchers.IO) {
            val result = mutableMapOf<TelemetrySeries, List<com.github.mikephil.charting.data.Entry>>()

            when (type) {
                ChartType.ALTITUDE -> {
                    val data = MapUtils.getPuntiInterpolati(geoPuntiPercorso)
                    if (data.isNotEmpty()) {
                        result[TelemetrySeries.ALTITUDE] = data
                    }
                }
                ChartType.EBIKE -> {
                    series.forEach { s ->
                        val selector: (Track) -> Float = when (s) {
                            TelemetrySeries.BATTERY -> { { it.batteryPercent?.toFloat() ?: 0f } }
                            TelemetrySeries.ASSIST -> { { it.assistLevel?.toFloat() ?: 0f } }
                            TelemetrySeries.POWER -> { { it.power?.toFloat() ?: 0f } }
                            TelemetrySeries.CADENCE -> { { it.cadence?.toFloat() ?: 0f } }
                            else -> { { 0f } }
                        }
                        val data = MapUtils.getPuntiInterpolatiTrack(trackPuntiCompleti, selector)
                        // Aggiungiamo la serie solo se contiene almeno un valore diverso da 0
                        if (data.any { it.y != 0f }) {
                            result[s] = data
                        }
                    }
                }
                ChartType.HEART_RATE -> {
                    val data = MapUtils.getPuntiInterpolatiTrack(trackPuntiCompleti) { it.heartRate?.toFloat() ?: 0f }
                    // Aggiungiamo la serie solo se contiene almeno un valore diverso da 0
                    if (data.any { it.y != 0f }) {
                        result[TelemetrySeries.HR] = data
                    }
                }
            }
            result
        }
    }

    fun listDirectory(remotePath: String = "") {
        viewModelScope.launch(Dispatchers.IO) {
            _ftpDownloadStatus.postValue(Event("Richiesta lista mappe dal server..."))

            val prefs = PreferenceManager.getDefaultSharedPreferences(getApplication())
            val serverUrl = ServerConfig.filesUrl(prefs)
            val token = SecureTokenManager.getToken(getApplication())

            if (serverUrl.isEmpty()) {
                _ftpDownloadStatus.postValue(Event("Errore: URL Server NAS non configurato nelle impostazioni"))
                return@launch
            }
            if (token.isEmpty()) {
                _ftpDownloadStatus.postValue(Event("Errore: Token di autenticazione NAS mancante nelle impostazioni"))
                return@launch
            }

            try {
                //val url = URL("$serverUrl/api/list?path=Cloud")
                val url = URL(ServerConfig.filesUrl(prefs) + "/api/list?path=Cloud")
                val connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 15000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/json")
                }

                when (val responseCode = connection.responseCode) {
                    200 -> {
                        val responseText = connection.inputStream.bufferedReader().use { it.readText() }
                        val jsonObject = JSONObject(responseText)
                        val entriesArray = jsonObject.optJSONArray("entries")
                        val fileList = mutableListOf<String>()

                        if (entriesArray != null) {
                            for (i in 0 until entriesArray.length()) {
                                val item = entriesArray.getJSONObject(i)
                                val isDir = item.optBoolean("isDir", false)
                                val name = item.optString("name", "")
                                // Filtriamo solo file (es. mappe .map, .zip, ecc.)
                                if (!isDir && name.isNotEmpty()) {
                                    fileList.add(name)
                                }
                            }
                        }
                        _ftpFileList.postValue(Event(fileList))
                    }
                    401 -> {
                        _ftpDownloadStatus.postValue(Event("Autenticazione fallita (401): Token non autorizzato dal server"))
                    }
                    429 -> {
                        _ftpDownloadStatus.postValue(Event("Troppe richieste (429): IP temporaneamente bloccato"))
                    }
                    else -> {
                        _ftpDownloadStatus.postValue(Event("Errore server ($responseCode): ${connection.responseMessage}"))
                    }
                }
            } catch (e: Exception) {
                Log.e("NAS_LIST", "Errore connessione HTTP backend", e)
                _ftpDownloadStatus.postValue(Event("Errore connessione server: ${e.message}"))
            }
        }
    }

    fun downloadFileFromFtp(percorsoFileRemoto: String) {
        val context = getApplication<Application>()
        val nomeFile = percorsoFileRemoto.substringAfterLast("/")
        
        _downloadFileName.value = nomeFile
        _isDownloading.value = true
        _downloadProgress.value = 0
        
        val intent = Intent(context, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START_DOWNLOAD
            putExtra(DownloadService.EXTRA_FILE_PATH, percorsoFileRemoto)
        }

        context.startForegroundService(intent)
    }

    fun requestMapInvalidate() {
        _mapInvalidateRequest.postValue(Event(Unit))
    }

    fun setDownloading(downloading: Boolean) {
        _isDownloading.postValue(downloading)
    }

    fun setDownloadProgress(progress: Int) {
        _downloadProgress.postValue(progress)
    }

    fun setDownloadFileName(name: String) {
        _downloadFileName.postValue(name)
    }

    fun postFtpStatus(message: String) {
        _ftpDownloadStatus.postValue(Event(message))
    }
}

data class LocationData(val geoPoint: GeoPoint, val bearing: Float)
