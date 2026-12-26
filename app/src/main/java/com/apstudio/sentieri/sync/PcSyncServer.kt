package com.apstudio.sentieri.sync

import android.content.Context
import android.os.Environment
import android.util.Log
import com.apstudio.sentieri.db.Sentieri
import com.apstudio.sentieri.db.SentieriRepo
import com.apstudio.sentieri.db.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

private const val TAG = "PcSyncServer"

class PcSyncServer(
    private val context: Context,
    private val port: Int = 8080,
    private val repository: SentieriRepo,
    private val onClientConnected: (clientInfo: String) -> Unit,
    private val onLogActivity: (message: String) -> Unit
) {

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var isRunning = false
    private val executor = Executors.newFixedThreadPool(4)
    private val scope = CoroutineScope(Dispatchers.IO)

    fun start() {
        if (isRunning) return
        isRunning = true

        scope.launch {
            try {
                serverSocket = ServerSocket(port)
                //Log.d(TAG, "Server HTTP in ascolto sulla porta $port")
                onLogActivity("Server HTTP in ascolto sulla porta $port")

                while (isRunning) {
                    val socket = serverSocket?.accept() ?: break
                    executor.execute { handleClientSocket(socket) }
                }
            } catch (e: Exception) {
                if (isRunning) {
                    Log.e(TAG, "Errore server HTTP", e)
                    onLogActivity("Errore server HTTP: ${e.localizedMessage}")
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
            executor.shutdown()
            //Log.d(TAG, "Server HTTP fermato")
            onLogActivity("Server HTTP fermato")
        } catch (e: Exception) {
            Log.e(TAG, "Errore durante arresto server HTTP", e)
        }
        serverSocket = null
    }

    private fun findPhotoFile(fileName: String): File? {
        var name = fileName.trim()
        try { name = java.net.URLDecoder.decode(name, "UTF-8") } catch (_: Exception) {}
        name = name.substringBefore("?").substringBefore("#").substringAfterLast("/")
        if (name.isBlank()) return null

        @Suppress("DEPRECATION")
        val appMediaDir = context.externalMediaDirs.firstOrNull()
            ?: context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
            ?: context.cacheDir
        val dirs = listOfNotNull(
            File(appMediaDir, "Foto"),
            context.getExternalFilesDir("Foto"),
            context.getExternalFilesDir(null),
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Android/media/com.apstudio.sentieri/Foto")
        )

        for (dir in dirs) {
            val file = File(dir, name)
            if (file.exists() && file.length() > 0 && file.canRead()) return file
        }
        val direct = File(fileName)
        if (direct.exists() && direct.length() > 0 && direct.canRead()) return direct
        return null
    }

    private fun findVoiceFile(fileName: String): File? {
        var name = fileName.trim()
        try { name = java.net.URLDecoder.decode(name, "UTF-8") } catch (_: Exception) {}
        name = name.substringBefore("?").substringBefore("#").substringAfterLast("/")
        if (name.isBlank()) return null

        @Suppress("DEPRECATION")
        val appMediaDir = context.externalMediaDirs.firstOrNull()
            ?: context.getExternalFilesDir(null)
            ?: context.cacheDir
        val dirs = listOfNotNull(
            File(appMediaDir, "VoceWaypoint"),
            File(appMediaDir, "VoceWaypoints"),
            context.getExternalFilesDir("VoiceNotesWaypoint"),
            context.getExternalFilesDir("VoiceNotesWaypoints"),
            context.getExternalFilesDir("VoceWaypoint"),
            context.getExternalFilesDir(null),
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Android/media/com.apstudio.sentieri/VoceWaypoint")
        )

        for (dir in dirs) {
            val file = File(dir, name)
            if (file.exists() && file.length() > 0 && file.canRead()) return file
        }
        val direct = File(fileName)
        if (direct.exists() && direct.length() > 0 && direct.canRead()) return direct
        return null
    }

    private data class HttpRequest(
        val method: String,
        val uri: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun parseHttpRequest(inputStream: java.io.InputStream): HttpRequest? {
        val headerBuffer = java.io.ByteArrayOutputStream()
        var headerEndIndex = -1
        var headerDelimiterLen = 4

        val tempBuf = ByteArray(1024)
        while (true) {
            val r = inputStream.read(tempBuf)
            if (r <= 0) break
            headerBuffer.write(tempBuf, 0, r)
            val bytes = headerBuffer.toByteArray()

            for (i in 0 until bytes.size - 3) {
                if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte() &&
                    bytes[i + 2] == 13.toByte() && bytes[i + 3] == 10.toByte()) {
                    headerEndIndex = i
                    headerDelimiterLen = 4
                    break
                }
            }
            if (headerEndIndex != -1) break

            for (i in 0 until bytes.size - 1) {
                if (bytes[i] == 10.toByte() && bytes[i + 1] == 10.toByte()) {
                    headerEndIndex = i
                    headerDelimiterLen = 2
                    break
                }
            }
            if (headerEndIndex != -1) break
            if (bytes.size > 65536) break
        }

        val allBytesSoFar = headerBuffer.toByteArray()
        if (headerEndIndex == -1) return null

        val headerString = String(allBytesSoFar, 0, headerEndIndex, Charsets.UTF_8)
        val lines = headerString.split("\r\n", "\n")
        if (lines.isEmpty()) return null

        val firstLineParts = lines[0].split(" ")
        if (firstLineParts.size < 2) return null

        val method = firstLineParts[0].uppercase()
        val uri = firstLineParts[1]

        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(":")
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0

        val bodyStart = headerEndIndex + headerDelimiterLen
        val initialBodyLen = allBytesSoFar.size - bodyStart

        val bodyOutputStream = java.io.ByteArrayOutputStream(contentLength)
        if (initialBodyLen > 0) {
            val availableBodyInHeader = Math.min(initialBodyLen, contentLength)
            bodyOutputStream.write(allBytesSoFar, bodyStart, availableBodyInHeader)
        }

        val buffer = ByteArray(8192)
        while (bodyOutputStream.size() < contentLength) {
            val needed = contentLength - bodyOutputStream.size()
            val toRead = Math.min(buffer.size, needed)
            val read = inputStream.read(buffer, 0, toRead)
            if (read <= 0) break
            bodyOutputStream.write(buffer, 0, read)
        }

        val bodyString = bodyOutputStream.toString("UTF-8")
        return HttpRequest(method, uri, headers, bodyString)
    }

    private fun handleClientSocket(socket: Socket) {
        val startTime = System.currentTimeMillis()
        val clientIp = socket.inetAddress?.hostAddress ?: "Sconosciuto"
        //Log.d(TAG, "Nuova connessione socket da $clientIp")
        onClientConnected("Connesso con PC: $clientIp")

        try {
            socket.soTimeout = 30000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val request = parseHttpRequest(input) ?: return
            val method = request.method
            val uri = request.uri
            //Log.d(TAG, "Richiesta HTTP: $method $uri da $clientIp")

            if (method == "OPTIONS") {
                sendResponse(output, 204, "No Content", "")
                return
            }

            runBlocking(Dispatchers.IO) {
                when {
                    // 1. GET /api/v1/info
                    uri.startsWith("/api/v1/info") || uri == "/info" -> {
                        onLogActivity("Richiesta INFO da $clientIp")
                        val sentieriList = repository.sentieriDao.getTuttiSentieriList()
                        val json = JSONObject().apply {
                            put("status", "ok")
                            put("app", "Sentieri")
                            put("version", "2.3.1")
                            put("sentieriCount", sentieriList.size)
                        }
                        //Log.d(TAG, "Risposta INFO inviata: ${sentieriList.size} sentieri presenti")
                        sendResponse(output, 200, "OK", json.toString())
                    }

                    // 2. GET /api/v1/index (Indice compatto UUID + timestamps per delta-sync)
                    uri.startsWith("/api/v1/index") || uri == "/index" -> {
                        onLogActivity("Richiesta Indice Sync da $clientIp")
                        val sentieriList = repository.sentieriDao.getTuttiSentieriList()
                        val indexObj = JSONObject()
                        sentieriList.forEach { s ->
                            val item = JSONObject().apply {
                                put("lastUpdate", s.lastUpdate)
                                put("nome", s.nome)
                            }
                            indexObj.put(s.uuid, item)
                        }
                        val root = JSONObject().put("index", indexObj)
                        //Log.d(TAG, "Risposta INDEX inviata per ${sentieriList.size} sentieri")
                        sendResponse(output, 200, "OK", root.toString())
                    }

                    // 3. GET /api/v1/sentieri (Metadata dei sentieri, ultra-veloce <10ms, NO full table scan)
                    uri.startsWith("/api/v1/sentieri") || uri.startsWith("/sentieri") -> {
                        onLogActivity("Richiesta Elenco Sentieri da $clientIp")
                        val sentieri = repository.sentieriDao.getTuttiSentieriList()
                        val jsonArray = JSONArray()
                        sentieri.forEach { s ->
                            val dto = SentieroDto.fromEntity(s)
                            jsonArray.put(dto.toJson())
                        }
                        val elapsed = System.currentTimeMillis() - startTime
                        //Log.d(TAG, "Inviati ${sentieri.size} sentieri a $clientIp in ${elapsed}ms")
                        onLogActivity("Inviati ${sentieri.size} sentieri a $clientIp (${elapsed}ms)")
                        sendResponse(output, 200, "OK", jsonArray.toString())
                    }

                    // 4. GET /api/v1/punti?uuid=... (Punti GPS per uno specifico sentiero UUID)
                    uri.startsWith("/api/v1/punti") || uri.startsWith("/punti") -> {
                        val uuid = extractQueryParam(uri, "uuid")
                        if (uuid.isBlank()) {
                            Log.w(TAG, "Richiesta punti fallita: 'uuid' mancante")
                            sendResponse(output, 400, "Bad Request", JSONObject().put("error", "Parametro 'uuid' mancante").toString())
                        } else {
                            val sentiero = repository.sentieriDao.getByUuid(uuid)
                            val nomeSentiero = sentiero?.nome?.ifBlank { null } ?: uuid
                            val punti = repository.trackDao.getPointsByTrackUuid(uuid)
                            val jsonArray = JSONArray()
                            punti.forEach { p -> jsonArray.put(PuntoDto.fromEntity(p).toJson()) }
                            val elapsed = System.currentTimeMillis() - startTime
                            //Log.d(TAG, "Inviati ${punti.size} punti per: '$nomeSentiero' a $clientIp in ${elapsed}ms")
                            onLogActivity("Inviati ${punti.size} punti per: $nomeSentiero")
                            sendResponse(output, 200, "OK", jsonArray.toString())
                        }
                    }

                    // 5. GET /api/v1/poi?uuid=...
                    uri.startsWith("/api/v1/poi") || uri.startsWith("/poi") -> {
                        val uuid = extractQueryParam(uri, "uuid")
                        val pois = if (uuid.isNotBlank()) repository.poiDao.getPoisByTrackUuid(uuid) else repository.poiDao.listPoiDB()
                        val jsonArray = JSONArray()
                        pois.forEach { p -> jsonArray.put(PoiDto.fromEntity(p).toJson()) }
                        //Log.d(TAG, "Inviati ${pois.size} POI a $clientIp")
                        onLogActivity("Inviati ${pois.size} POI")
                        sendResponse(output, 200, "OK", jsonArray.toString())
                    }

                    // 6. GET /api/v1/foto?uuid=...
                    uri.startsWith("/api/v1/foto") || uri.startsWith("/foto") -> {
                        val uuid = extractQueryParam(uri, "uuid")
                        val fotos = if (uuid.isNotBlank()) repository.fotoPoiDao.getFotosByTrackUuid(uuid) else repository.fotoPoiDao.listFotoPoiDB()
                        val jsonArray = JSONArray()
                        fotos.forEach { f -> jsonArray.put(FotoDto.fromEntity(f).toJson()) }
                        //Log.d(TAG, "Inviate info per ${fotos.size} foto a $clientIp")
                        onLogActivity("Inviate info per ${fotos.size} foto")
                        sendResponse(output, 200, "OK", jsonArray.toString())
                    }

                    // 7. GET /api/v1/files/foto?name=... (Download file fisico immagine foto)
                    uri.startsWith("/api/v1/files/foto") || uri.startsWith("/files/foto") -> {
                        val name = extractQueryParam(uri, "name").ifBlank { extractQueryParam(uri, "path") }
                        val file = findPhotoFile(name)
                        if (file != null) {
                            val mime = when {
                                name.endsWith(".png", true) -> "image/png"
                                name.endsWith(".webp", true) -> "image/webp"
                                else -> "image/jpeg"
                            }
                            //Log.d(TAG, "Invio file foto: ${file.name} (${file.length()} byte)")
                            onLogActivity("Invio file foto: ${file.name}")
                            sendFileResponse(output, file, mime)
                        } else {
                            Log.w(TAG, "File foto non trovato: $name")
                            sendResponse(output, 404, "Not Found", JSONObject().put("error", "File foto non trovato: $name").toString())
                        }
                    }

                    // 8. GET /api/v1/files/voce?name=... (Download file fisico audio nota vocale)
                    uri.startsWith("/api/v1/files/voce") || uri.startsWith("/files/voce") -> {
                        val name = extractQueryParam(uri, "name").ifBlank { extractQueryParam(uri, "path") }
                        val file = findVoiceFile(name)
                        if (file != null) {
                            //Log.d(TAG, "Invio file audio voce: ${file.name} (${file.length()} byte)")
                            onLogActivity("Invio file audio: ${file.name}")
                            sendFileResponse(output, file, "audio/m4a")
                        } else {
                            Log.w(TAG, "File audio non trovato: $name")
                            sendResponse(output, 404, "Not Found", JSONObject().put("error", "File audio non trovato: $name").toString())
                        }
                    }

                    // 9. POST /api/v1/sync (Riceve e salva dati inviati dal PC)
                    (uri.startsWith("/api/v1/sync") || uri == "/sync") && method == "POST" -> {
                        onLogActivity("Ricevuto payload SYNC POST dal PC")
                        val body = request.body
                        val jsonRoot = JSONObject(body)

                        var sentieriImportati = 0
                        var puntiImportati = 0

                        if (jsonRoot.has("sentieri")) {
                            val sentieriArray = jsonRoot.getJSONArray("sentieri")
                            for (i in 0 until sentieriArray.length()) {
                                val sObj = sentieriArray.getJSONObject(i)
                                val dto = SentieroDto.fromJson(sObj)

                                val targetUuid = if (dto.uuid.isNotBlank()) dto.uuid else UUID.randomUUID().toString()
                                val existingByUuid = repository.sentieriDao.getByUuid(targetUuid)
                                val targetId = existingByUuid?.id ?: 0

                                val entity = Sentieri(
                                    id = targetId,
                                    nome = dto.nome,
                                    descrizione = dto.descrizione,
                                    lunghezza = dto.lunghezza,
                                    dislivello = dto.dislivello,
                                    discesa = dto.discesa,
                                    HrMed = dto.hrMed,
                                    HrMax = dto.hrMax,
                                    DataOra = dto.dataOra,
                                    TempMedia = dto.tempMedia,
                                    TempMax = dto.tempMax,
                                    TempMin = dto.tempMin,
                                    DataFine = dto.dataFine,
                                    TempoTot = dto.tempoTot,
                                    TempoInMov = dto.tempoInMov,
                                    MediaVel = dto.mediaVel,
                                    uuid = targetUuid,
                                    lastUpdate = if (dto.lastUpdate > 0) dto.lastUpdate else System.currentTimeMillis()
                                )
                                val savedIdLong = repository.sentieriDao.upsert(entity)
                                val actualId = if (targetId != 0) targetId else savedIdLong.toInt()
                                sentieriImportati++

                                if (sObj.has("punti")) {
                                    val puntiArray = sObj.getJSONArray("punti")
                                    val trackList = mutableListOf<Track>()
                                    for (j in 0 until puntiArray.length()) {
                                        val pObj = puntiArray.getJSONObject(j)
                                        val pDto = PuntoDto.fromJson(pObj)
                                        val t = Track(
                                            Trackid = actualId,
                                            Latit = pDto.lat.toFloat(),
                                            Longit = pDto.lon.toFloat(),
                                            Ele = pDto.ele.toFloat(),
                                            Ora = pDto.time,
                                            trackUuid = targetUuid,
                                            batteryPercent = pDto.batteryPercent,
                                            cadence = pDto.cadence,
                                            assistLevel = pDto.assistLevel,
                                            power = pDto.power,
                                            heartRate = pDto.heartRate
                                        )
                                        trackList.add(t)
                                    }
                                    if (trackList.isNotEmpty()) {
                                        repository.trackDao.upsertPoints(trackList)
                                        puntiImportati += trackList.size
                                    }
                                }

                                if (sObj.has("pois")) {
                                    val poisArray = sObj.getJSONArray("pois")
                                    for (j in 0 until poisArray.length()) {
                                        val pObj = poisArray.getJSONObject(j)
                                        val pDto = PoiDto.fromJson(pObj)
                                        val poiEntity = com.apstudio.sentieri.db.PoiDB(
                                            Trackid = actualId,
                                            trackUuid = targetUuid,
                                            Latit = pDto.lat,
                                            Longit = pDto.lon,
                                            Ele = pDto.ele,
                                            NomePOI = pDto.nome,
                                            DescrPOI = pDto.descr,
                                            Time = pDto.time,
                                            UriPath = pDto.uriPath,
                                            uuid = if (pDto.uuid.isNotBlank()) pDto.uuid else UUID.randomUUID().toString(),
                                            lastUpdate = if (pDto.lastUpdate > 0) pDto.lastUpdate else System.currentTimeMillis()
                                        )
                                        repository.poiDao.upsert(poiEntity)
                                    }
                                }
                            }
                        }

                        //Log.d(TAG, "Sincronizzati dal PC: $sentieriImportati sentieri, $puntiImportati punti")
                        onLogActivity("Ricevuti dal PC: $sentieriImportati sentieri, $puntiImportati punti")
                        val responseJson = JSONObject().apply {
                            put("status", "ok")
                            put("importedSentieri", sentieriImportati)
                            put("importedPunti", puntiImportati)
                        }
                        sendResponse(output, 200, "OK", responseJson.toString())
                    }

                    else -> {
                        Log.w(TAG, "Endpoint non trovato: $uri")
                        sendResponse(output, 404, "Not Found", JSONObject().put("error", "Endpoint non trovato").toString())
                    }
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Errore durante gestione client HTTP ($clientIp)", e)
            onLogActivity("Errore connessione con $clientIp: ${e.localizedMessage}")
        } finally {
            try { socket.shutdownOutput() } catch (_: Exception) {}
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun extractQueryParam(uri: String, paramName: String): String {
        val qIndex = uri.indexOf("?")
        if (qIndex < 0) return ""
        val query = uri.substring(qIndex + 1)
        return query.split("&")
            .firstOrNull { it.startsWith("$paramName=") }
            ?.substringAfter("=") ?: ""
    }

    private fun sendFileResponse(out: OutputStream, file: File, contentType: String) {
        val length = file.length()
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: $length\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        file.inputStream().use { input ->
            val buffer = ByteArray(16384)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                out.write(buffer, 0, read)
            }
        }
        out.flush()
    }

    private fun sendResponse(out: OutputStream, statusCode: Int, statusText: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $statusCode $statusText\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
                "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) {
            out.write(bytes)
        }
        out.flush()
    }
}
