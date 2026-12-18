package com.apstudio.sentieri.db

import android.content.Context
import android.location.Location
import android.os.Looper
import androidx.core.content.edit
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.apstudio.sentieri.MapUtils
import com.example.levo_sdk.domain.model.BtDevice
import com.example.levo_sdk.domain.model.BtMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import net.federicomatera.agpxp.models.WayPoint
import org.osmdroid.util.GeoPoint
import java.sql.Timestamp
import java.util.concurrent.CopyOnWriteArrayList

object LocationRepository {
    private const val TEMP_TRACK_ID = -100
    private const val MOVING_AVERAGE_WINDOW_SIZE = 15
    private const val GPS_ALTITUDE_SPIKE_THRESHOLD = 25.0
    private const val MIN_VARIATION_THRESHOLD_GPS = 2.0
    private const val MIN_VARIATION_THRESHOLD_BARO = 0.5 // Più sensibile per il barometro
    private const val SLOPE_CALCULATION_DISTANCE_THRESHOLD = 25.0
    private const val WARMUP_READINGS_TO_DISCARD = 8
    private const val EMA_ALFA = 0.21

    // Stato sessione
    private val _isRecording = MutableLiveData(false)
    val isRecordingLiveData: LiveData<Boolean> = _isRecording
    var isRecording: Boolean
        get() = _isRecording.value ?: false
        set(value) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                _isRecording.value = value
            } else {
                _isRecording.postValue(value)
            }
        }

    var oraInizio = 0L
    var isFixed = false
    var normalPressure = 1013.25f
    var usaBaro = false
    var numSat: Int = 0

    // Accumulatori
    private var accumuloDistanzaMetri = 0
    private var accumuloDislivPiu = 0.0
    private var accumuloDislivMeno = 0.0
    private var secondiMovimento = 0L

    // Variabili elaborazione
    private var oldPunto = GeoPoint(0.0, 0.0, 0.0)
    private var oldQuotaEMA: Double? = null
    private var lastRecordedAltitudeForSum: Double? = null
    private var referencePointForSlope: GeoPoint? = null
    private var discardedGpsPointsCount = 0
    private val gpsAltitudeHistory = ArrayDeque<Double>(MOVING_AVERAGE_WINDOW_SIZE)
    private var previousFilteredAltitude: Double? = null
    private var rejectedGpsPointsCount = 0 // Per il recupero dello spike filter

    // LiveData per UI
    private val _location = MutableLiveData<Location>()
    val location: LiveData<Location> = _location

    private val _distanzaMetri = MutableLiveData(0)
    val distanzaMetri: LiveData<Int> = _distanzaMetri

    private val _dislivPiu = MutableLiveData(0.0)
    val dislivPiu: LiveData<Double> = _dislivPiu

    private val _dislivMeno = MutableLiveData(0.0)
    val dislivMeno: LiveData<Double> = _dislivMeno

    private val _quota = MutableLiveData(0)
    val quota: LiveData<Int> = _quota

    //variabili calcolo pendenza
    private val _pendenza = MutableLiveData(0)
    val pendenza: LiveData<Int> = _pendenza
    private const val SLOPE_WINDOW_SIZE = 5 // Numero di campioni per la media della pendenza
    private val slopeHistory = ArrayDeque<Int>(SLOPE_WINDOW_SIZE)

    private val _velocitaKmhFloat = MutableLiveData(0.0f)
    val velocitaKmhFloat: LiveData<Float> = _velocitaKmhFloat

    private val _velocitaKmh = MutableLiveData(0)
    val velocitaKmh: LiveData<Int> = _velocitaKmh

    @Volatile
    private var currentActivityType: String = "mtb"

    fun setActivityType(type: String) {
        currentActivityType = type.lowercase().trim()
    }

    private val _secondiMovimento = MutableLiveData(0L)
    val secondiMovimentoLiveData: LiveData<Long> = _secondiMovimento

    private val _tempoTrascorso = MutableLiveData("00:00:00")
    val tempoTrascorso: LiveData<String> = _tempoTrascorso

    private val _gpsStatus = MutableLiveData("stopped")
    val gpsStatus: LiveData<String> = _gpsStatus

    // MSL Altitude (Richiesta dal parser NMEA del Service)
    private val _mslAltitude = MutableLiveData(0.0)

    private var geoidSeparation: Double? = null

    private val _isCalibrato = MutableLiveData(false)
    val isCalibrato: LiveData<Boolean> = _isCalibrato
    private var calibratoInterno: Boolean = false // Variabile per i calcoli

    // --- BLUETOOTH / E-BIKE ---
    private val _btIsConnected = MutableLiveData(false)
    val btIsConnected: LiveData<Boolean> = _btIsConnected

    private val _btConnectedDeviceName = MutableLiveData<String>()

    private val _btStatus = MutableLiveData("Disconnesso")
    val btStatus: LiveData<String> = _btStatus

    private val _ebikeMessage = MutableLiveData<BtMessage>()
    val ebikeMessage: LiveData<BtMessage> = _ebikeMessage

    private val _btDevices = MutableLiveData<List<BtDevice>>(emptyList())
    val btDevices: LiveData<List<BtDevice>> = _btDevices

    private val _btIsScanning = MutableLiveData(false)

    // --- BLUETOOTH / FASCIA CARDIO (HEART RATE) ---
    private val _hrIsConnected = MutableLiveData(false)
    val hrIsConnected: LiveData<Boolean> = _hrIsConnected

    private val _heartRate = MutableLiveData(0)
    val heartRate: LiveData<Int> = _heartRate

    private val _hrStatus = MutableLiveData("Disconnesso")
    val hrStatus: LiveData<String> = _hrStatus

    private val _hrDevices = MutableLiveData<List<BtDevice>>(emptyList())
    val hrDevices: LiveData<List<BtDevice>> = _hrDevices

    // Accumulo per statistiche cardio della sessione (HrMed e HrMax)
    val heartRateHistory = CopyOnWriteArrayList<Int>()

    // Dati traccia
    val trackPointsList = mutableListOf<GeoPoint>()
    val puntiGPS = CopyOnWriteArrayList<WayPoint>()
    private val _newTrackPoint = MutableLiveData<GeoPoint>()
    val newTrackPoint: LiveData<GeoPoint> = _newTrackPoint

    private val _trackPoints = MutableLiveData<List<GeoPoint>>()
    val trackPoints: LiveData<List<GeoPoint>> = _trackPoints

    private val repositoryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun processNewLocation(context: Context, loc: Location, msl: Double?, baroPress: Float) {
        _location.postValue(loc)

        // Determinazione dell'altitudine SLM (MSL)
        // 1. Usiamo l'altitudine MSL se fornita dal Service (Android 14+ o NMEA recente)
        // 2. Altrimenti usiamo la correzione del geoide se disponibile
        // 3. Fallback all'altitudine ellissoidale
        val currentGpsAlt = loc.altitude
        val mslValida = when {
            msl != null && msl != 0.0 -> msl
            geoidSeparation != null -> currentGpsAlt - geoidSeparation!!
            else -> currentGpsAlt
        }
        updateMslAltitude(mslValida)

        // Calcola altitudine barometrica se possibile, anche se non stiamo registrando,
        // per permettere la visualizzazione in tempo reale della quota nel cruscotto.
        val altitudineBarometrica = if (usaBaro && calibratoInterno) {
            MapUtils.calcolaAltitudineIpso(baroPress, normalPressure).toDouble()
        } else null

        // Aggiorna la quota LiveData (usata dal cruscotto)
        if (altitudineBarometrica != null) {
            // Se siamo in modalità BARO, applichiamo il filtro EMA e aggiorniamo la quota
            val filtered = (EMA_ALFA * altitudineBarometrica) + ((1 - EMA_ALFA) * (oldQuotaEMA ?: altitudineBarometrica))
            oldQuotaEMA = filtered
            _quota.postValue(filtered.toInt())
        } else {
            _quota.postValue(mslValida.toInt())
        }

        if (!isRecording) return

        val speedKmhFloat = loc.speed * 3.6f
        updateVelocita(speedKmhFloat)

        // Usiamo la quota filtrata (se disponibile) o quella MSL per il punto della traccia
        val quotaPunto = oldQuotaEMA ?: mslValida
        val currentPoint = GeoPoint(loc.latitude, loc.longitude, quotaPunto)

        // Soglie adattive in base all'attività (mtb vs trekking)
        val minNoiseSpeed = if (currentActivityType == "trekking") 0.2f else 0.8f
        val minNoiseDistance = if (currentActivityType == "trekking") 0.8 else 2.0

        // Se la velocità è inferiore alla soglia e siamo molto vicini all'ultimo punto registrato,
        // ignoriamo il punto per evitare "rumore" nella traccia mentre si è fermi.
        if (speedKmhFloat < minNoiseSpeed && trackPointsList.isNotEmpty()) {
            val lastPoint = trackPointsList.last()
            val distanceFromLast = MapUtils.getDistanceInMeters(lastPoint, currentPoint)
            if (distanceFromLast < minNoiseDistance) {
                return // Esci senza aggiungere il punto alla lista né al DB
            }
        }
        // Lettura valori telemetrici attuali (E-bike e Heart Rate)
        val currentEbike = if (_btIsConnected.value == true) _ebikeMessage.value else null
        val currentBattery = currentEbike?.soc?.toIntOrNull()
        val currentCadence = currentEbike?.cadence?.toIntOrNull()
        val currentPower = currentEbike?.riderPower?.toIntOrNull() ?: currentEbike?.motorPower?.toIntOrNull()
        val currentAssistLevel = when (currentEbike?.assistLevel?.uppercase()) {
            "ECO" -> 1
            "TRAIL", "SPORT" -> 2
            "TURBO" -> 3
            "OFF" -> 0
            else -> currentEbike?.assistLevel?.toIntOrNull()
        }
        val currentHr = if (_hrIsConnected.value == true && (_heartRate.value ?: 0) > 30) _heartRate.value else null

        // 1. Aggiungiamo SEMPRE il punto alla traccia visiva sulla mappa,
        // anche durante il warm-up, altrimenti la linea non appare.
        trackPointsList.add(currentPoint)
        val ts = Timestamp(System.currentTimeMillis())
        val wayPoint = WayPoint(
            latitude = currentPoint.latitude,
            longitude = currentPoint.longitude,
            elevation = currentPoint.altitude,
            time = ts,
            power = currentPower,
            assistLevel = currentAssistLevel,
            batteryPercent = currentBattery,
            heartRate = currentHr,
            cadence = currentCadence
        )
        puntiGPS.add(wayPoint)
        _newTrackPoint.postValue(currentPoint)
        _trackPoints.postValue(trackPointsList.toList())

        // Salva punto nel DB real-time
        repositoryScope.launch {
            val db = SentieriDB.getInstance(context)
            db.trackDao().insertDB(
                Track(
                    Id = 0,
                    Trackid = TEMP_TRACK_ID,
                    Latit = currentPoint.latitude.toFloat(),
                    Longit = currentPoint.longitude.toFloat(),
                    Ele = currentPoint.altitude.toFloat(),
                    Ora = ts.toString(),
                    batteryPercent = currentBattery,
                    cadence = currentCadence,
                    assistLevel = currentAssistLevel,
                    power = currentPower,
                    heartRate = currentHr
                )
            )
        }
        saveSessionState(context)

        // 2. Logica di Warm-up (solo per i calcoli statistici di dislivello e distanza)
        if (!isFixed) {
            if (oldPunto.latitude == 0.0) {
                oldPunto = currentPoint
                referencePointForSlope = currentPoint
                if (usaBaro && calibratoInterno) {
                    isFixed = true
                }
            }
            if (!(usaBaro && calibratoInterno)) {
                if (discardedGpsPointsCount < WARMUP_READINGS_TO_DISCARD) {
                    discardedGpsPointsCount++
                    return // Salta i calcoli statistici per ora
                }
                isFixed = true
                oldPunto = currentPoint
                referencePointForSlope = currentPoint
            }
        }

        // 3. Calcoli statistici (vengono eseguiti solo se isFixed == true)
        if (isFixed && oldPunto.latitude != 0.0) {
            val deltaDist = MapUtils.getDistanceInMeters(oldPunto, currentPoint)
            
            // Filtro "Anti-Spike" sulla distanza: se il salto è > 1000m in un singolo step,
            // è un errore di posizionamento o un riavvio post-crash. Lo ignoriamo per le statistiche.
            if (deltaDist < 1000.0) {
                accumuloDistanzaMetri += deltaDist
                _distanzaMetri.postValue(accumuloDistanzaMetri)
            } else {
                // Log o gestione del salto (es. reset di oldPunto senza accumulare distanza)
            }

            if (usaBaro && calibratoInterno) {
                updateGainLossBaro(quotaPunto)
            } else {
                updateGainLossGps(mslValida) // Passiamo solo la quota msl
            }
        }
        if (speedKmhFloat > 1.5f) { // Calcola pendenza solo in movimento
            referencePointForSlope?.let { ref ->
                val dist = ref.distanceToAsDouble(currentPoint)
                if (dist >= SLOPE_CALCULATION_DISTANCE_THRESHOLD) {
                    // 1. Calcolo pendenza istantanea
                    var instantSlope = ((currentPoint.altitude - ref.altitude) / dist * 100).toInt()

                    // 2. Deadband: se è quasi piatta, forziamo a 0
                    if (instantSlope in -1..1) {
                        instantSlope = 0
                    }

                    // 3. Media mobile per stabilizzare il valore
                    slopeHistory.addLast(instantSlope)
                    if (slopeHistory.size > SLOPE_WINDOW_SIZE) {
                        slopeHistory.removeFirst()
                    }

                    val averagedSlope = slopeHistory.average().toInt()
                    _pendenza.postValue(averagedSlope)

                    referencePointForSlope = currentPoint
                }
            }
        } else {
            _pendenza.postValue(0)
            slopeHistory.clear() // Reset della memoria quando ci si ferma
        }

        oldPunto = currentPoint
    }

    private fun updateGainLossGps(alt: Double) {
        // RECUPERO DA SPIKE: se scartiamo troppi punti, resettiamo il riferimento
        if (previousFilteredAltitude != null && kotlin.math.abs(alt - previousFilteredAltitude!!) > GPS_ALTITUDE_SPIKE_THRESHOLD) {
            rejectedGpsPointsCount++
            if (rejectedGpsPointsCount < 4) return // Scarta il punto
            else {
                // Dopo 4 rifiuti, forziamo il reset sulla nuova quota per sbloccare il calcolo
                gpsAltitudeHistory.clear()
                rejectedGpsPointsCount = 0
            }
        } else {
            rejectedGpsPointsCount = 0
        }

        gpsAltitudeHistory.addLast(alt)
        if (gpsAltitudeHistory.size > MOVING_AVERAGE_WINDOW_SIZE) gpsAltitudeHistory.removeFirst()
        val currentFiltered = gpsAltitudeHistory.average()

        if (lastRecordedAltitudeForSum == null) lastRecordedAltitudeForSum = currentFiltered
        val delta = currentFiltered - lastRecordedAltitudeForSum!!

        if (kotlin.math.abs(delta) >= MIN_VARIATION_THRESHOLD_GPS) {
            if (delta > 0) accumuloDislivPiu += delta else accumuloDislivMeno -= delta
            _dislivPiu.postValue(accumuloDislivPiu)
            _dislivMeno.postValue(accumuloDislivMeno)
            lastRecordedAltitudeForSum = currentFiltered
        }
        previousFilteredAltitude = currentFiltered
    }

    fun updateGainLossBaro(alt: Double) {
        val filtered = oldQuotaEMA ?: alt
        if (lastRecordedAltitudeForSum == null) lastRecordedAltitudeForSum = filtered
        val delta = filtered - lastRecordedAltitudeForSum!!

        // Soglia più bassa per maggiore precisione barometrica
        if (kotlin.math.abs(delta) >= MIN_VARIATION_THRESHOLD_BARO) {
            if (delta > 0) accumuloDislivPiu += delta else accumuloDislivMeno -= delta
            _dislivPiu.postValue(accumuloDislivPiu)
            _dislivMeno.postValue(accumuloDislivMeno)
            lastRecordedAltitudeForSum = filtered
        }
    }


    fun updateVelocita(vFloat: Float) {
        _velocitaKmhFloat.postValue(vFloat)
        _velocitaKmh.postValue(vFloat.toInt())
    }

    fun updateVelocita(vInt: Int) {
        updateVelocita(vInt.toFloat())
    }

    fun updateMslAltitude(a: Double) { _mslAltitude.postValue(a) }
    fun updateGeoidSeparation(s: Double) { geoidSeparation = s }
    fun updateGpsStatus(s: String) { _gpsStatus.postValue(s) }

    fun updateBtConnectionState(connected: Boolean, deviceName: String? = null) {
        _btIsConnected.postValue(connected)
        deviceName?.let { _btConnectedDeviceName.postValue(it) }
    }

    fun updateBtStatus(status: String) {
        _btStatus.postValue(status)
    }

    fun updateEbikeMessage(message: BtMessage) {
        if (_ebikeMessage.value != message) {
            _ebikeMessage.postValue(message)
        }
    }

    fun updateBtDevices(devices: List<BtDevice>) {
        _btDevices.postValue(devices)
    }

    fun updateBtScanning(isScanning: Boolean) {
        _btIsScanning.postValue(isScanning)
    }

    // --- Metodi Heart Rate (Fascia Cardio) ---
    fun updateHrConnectionState(connected: Boolean) {
        _hrIsConnected.postValue(connected)
        if (!connected) {
            _heartRate.postValue(0)
        }
    }

    fun updateHrStatus(status: String) {
        _hrStatus.postValue(status)
    }

    fun updateHeartRate(bpm: Int) {
        _heartRate.postValue(bpm)
        if (isRecording && bpm > 30) {
            heartRateHistory.add(bpm)
        }
    }

    fun updateHrDevices(devices: List<BtDevice>) {
        _hrDevices.postValue(devices)
    }

    fun baroCalibrato(valore: Boolean) {
        calibratoInterno = valore // Aggiorna per i calcoli interni
        _isCalibrato.postValue(valore) // Notifica l'UI
    }

    fun incrementMovementSeconds() {
        val curSpeed = _velocitaKmhFloat.value ?: 0.0f
        val minMovingSpeedThreshold = if (currentActivityType == "trekking") 0.3f else 1.0f

        if (isRecording && curSpeed >= minMovingSpeedThreshold) {
            secondiMovimento++
            _secondiMovimento.postValue(secondiMovimento)
        }
        // Aggiorna anche il tempo totale trascorso
        if (isRecording && oraInizio > 0) {
            val elapsed = System.currentTimeMillis() - oraInizio
            _tempoTrascorso.postValue(MapUtils.formatElapsedTime(elapsed))
        }
    }

    fun getFullTrackSnapshot(): List<GeoPoint> = trackPointsList.toList()

    fun saveSessionState(context: Context) {
        val prefs = context.getSharedPreferences("recording_session", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putBoolean("isRecording", isRecording)
            putLong("oraInizio", oraInizio)
            putInt("accumuloDistanzaMetri", accumuloDistanzaMetri)
            putFloat("accumuloDislivPiu", accumuloDislivPiu.toFloat())
            putFloat("accumuloDislivMeno", accumuloDislivMeno.toFloat())
            putLong("secondiMovimento", secondiMovimento)
            putBoolean("isFixed", isFixed)
            putBoolean("usaBaro", usaBaro)
            putBoolean("isCalibrato", calibratoInterno)
            putFloat("normalPressure", normalPressure)
            // Salva l'ultimo punto noto per evitare "salti" al riavvio
            putFloat("lastLat", oldPunto.latitude.toFloat())
            putFloat("lastLon", oldPunto.longitude.toFloat())
            putFloat("lastEle", oldPunto.altitude.toFloat())
            apply()
        }
    }

    fun restoreSessionState(context: Context) {
        val prefs = context.getSharedPreferences("recording_session", Context.MODE_PRIVATE)
        if (prefs.getBoolean("isRecording", false)) {
            isRecording = true
            oraInizio = prefs.getLong("oraInizio", 0L)
            accumuloDistanzaMetri = prefs.getInt("accumuloDistanzaMetri", 0)
            accumuloDislivPiu = prefs.getFloat("accumuloDislivPiu", 0.0f).toDouble()
            accumuloDislivMeno = prefs.getFloat("accumuloDislivMeno", 0.0f).toDouble()
            secondiMovimento = prefs.getLong("secondiMovimento", 0L)
            isFixed = prefs.getBoolean("isFixed", false)
            usaBaro = prefs.getBoolean("usaBaro", false)
            calibratoInterno = prefs.getBoolean("isCalibrato", false)
            _isCalibrato.value = calibratoInterno
            normalPressure = prefs.getFloat("normalPressure", 1013.25f)
            
            // Ripristina l'ultimo punto noto
            val lastLat = prefs.getFloat("lastLat", 0f).toDouble()
            val lastLon = prefs.getFloat("lastLon", 0f).toDouble()
            val lastEle = prefs.getFloat("lastEle", 0f).toDouble()
            if (lastLat != 0.0) {
                oldPunto = GeoPoint(lastLat, lastLon, lastEle)
                referencePointForSlope = oldPunto
            }

            // Ripristina i punti dal DB
            repositoryScope.launch {
                val db = SentieriDB.getInstance(context)
                val points = db.trackDao().getTraccia(TEMP_TRACK_ID)
                val geoPoints = points.map { 
                    GeoPoint(it.Latit.toDouble(), it.Longit.toDouble(), it.Ele.toDouble())
                }
                val wayPoints = points.map {
                    val ts = try {
                        Timestamp.valueOf(it.Ora)
                    } catch (_: Exception) {
                        Timestamp(System.currentTimeMillis())
                    }
                    WayPoint(
                        latitude = it.Latit.toDouble(),
                        longitude = it.Longit.toDouble(),
                        elevation = it.Ele.toDouble(),
                        time = ts,
                        power = it.power,
                        assistLevel = it.assistLevel,
                        batteryPercent = it.batteryPercent,
                        heartRate = it.heartRate,
                        cadence = it.cadence
                    )
                }
                
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    trackPointsList.clear()
                    trackPointsList.addAll(geoPoints)
                    puntiGPS.clear()
                    puntiGPS.addAll(wayPoints)
                    
                    _trackPoints.value = geoPoints
                    _distanzaMetri.value = accumuloDistanzaMetri
                    _dislivPiu.value = accumuloDislivPiu
                    _dislivMeno.value = accumuloDislivMeno
                    _secondiMovimento.value = secondiMovimento
                }
            }
        }
    }

    suspend fun finalizeSession(
        context: Context,
        realTrackId: Int,
        trackUuid: String,
        fallbackPoints: List<WayPoint> = emptyList()
    ) {
        val db = SentieriDB.getInstance(context)
        val updatedRows = db.trackDao().updateTrackSession(TEMP_TRACK_ID, realTrackId, trackUuid)
        
        // Se per qualsiasi motivo i punti temporanei nel DB sono andati persi o sono meno di quelli registrati in memoria,
        // utilizziamo la lista in memoria come fonte di verità assoluta.
        if (fallbackPoints.isNotEmpty() && updatedRows < fallbackPoints.size) {
            // Elimina eventuali record parziali già aggiornati con realTrackId
            db.trackDao().deleteTrack(realTrackId)
            
            // Inserisce l'intera sequenza di punti completa dalla memoria
            val tracksToInsert = fallbackPoints.map { wp ->
                Track(
                    Id = 0,
                    Trackid = realTrackId,
                    Latit = wp.latitude.toFloat(),
                    Longit = wp.longitude.toFloat(),
                    Ele = wp.elevation?.toFloat() ?: 0f,
                    Ora = wp.time?.toString() ?: Timestamp(System.currentTimeMillis()).toString(),
                    trackUuid = trackUuid,
                    batteryPercent = wp.batteryPercent,
                    cadence = wp.cadence,
                    assistLevel = wp.assistLevel,
                    power = wp.power,
                    heartRate = wp.heartRate
                )
            }
            // Inserimento a blocchi (batch da 500) per efficienza e per evitare limiti SQLite
            tracksToInsert.chunked(500).forEach { chunk ->
                db.trackDao().insertAll(chunk)
            }
        }
        
        clearTrack(context)
    }

    fun clearTrack(context: Context) {
        isRecording = false
        oraInizio = 0L
        isFixed = false
        accumuloDistanzaMetri = 0
        accumuloDislivPiu = 0.0
        accumuloDislivMeno = 0.0
        secondiMovimento = 0L
        oldPunto = GeoPoint(0.0, 0.0, 0.0)
        oldQuotaEMA = null
        lastRecordedAltitudeForSum = null
        referencePointForSlope = null
        discardedGpsPointsCount = 0
        gpsAltitudeHistory.clear()
        previousFilteredAltitude = null

        // Cancella preferenze
        context.getSharedPreferences("recording_session", Context.MODE_PRIVATE).edit { clear() }
        
        // Cancella punti temporanei e POI temporanei dal DB
        repositoryScope.launch {
            val db = SentieriDB.getInstance(context)
            db.trackDao().deleteTrack(TEMP_TRACK_ID)
            db.poiDao().deleteByTrackId(TEMP_TRACK_ID)
        }

        repositoryScope.launch(Dispatchers.Main) {
            trackPointsList.clear()
            puntiGPS.clear()
            _trackPoints.value = emptyList()
            _distanzaMetri.value = 0
            _dislivPiu.value = 0.0
            _dislivMeno.value = 0.0
            _quota.value = 0
            _pendenza.value = 0
            _velocitaKmh.value = 0
            _secondiMovimento.value = 0L
            _mslAltitude.value = 0.0
            _heartRate.value = 0
            heartRateHistory.clear()
        }
    }
}