package com.krossreg.frostbooksplayer.core.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.pocket_tts_engine.PocketTtsManager
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.net.NetworkInterface
import java.net.Inet4Address
import java.net.InetAddress
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import com.krossreg.frostbooksplayer.ui.toAudioBook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MediaCastServer(private val context: Context) {
    private var serverSocket: ServerSocket? = null
    private var isRunning = false
    private val ttsManager = PocketTtsManager.getInstance(context)
    private var cachedIp: String? = null

    private val pcmCache = mutableMapOf<String, CompletableDeferred<ByteArray>>()
    private val cacheLock = Any()
    private val prefetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var prefetchJob: Job? = null

    // Continuous TTS stream: sentences are synthesized in order on a background
    // coroutine and fed into this queue. The HTTP handler blocks on poll() and
    // writes each PCM chunk immediately, keeping the Cast receiver's audio
    // buffer fed without any inter-sentence gaps.
    private val streamQueue = LinkedBlockingQueue<ByteArray>()
    private val streamScope = CoroutineScope(
        Dispatchers.Default + SupervisorJob() + CoroutineName("cast-tts-stream")
    )
    private var streamJob: Job? = null
    @Volatile private var streamActive = false
    private var streamGeneration = 0

    // Cached TTS cover art, keyed by ebook ID. Populated by TtsPlayer so the
    // /art endpoint can serve ebook covers (the default audiobook-only lookup
    // will never find an ebook ID).
    private var ttsCoverId: Long = -1
    private var ttsCoverBytes: ByteArray? = null

    companion object {
        private const val TAG = "MediaCastServer"
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        Thread {
            try {
                // Bind to all interfaces explicitly with a larger backlog
                serverSocket = ServerSocket(0, 100, InetAddress.getByName("0.0.0.0"))
                val port = serverSocket?.localPort ?: return@Thread
                val ip = getLocalIpAddress() ?: "unknown"
                Log.d(TAG, "Server started on $ip:$port")
                
                while (isRunning) {
                    val socket = try {
                        serverSocket?.accept()
                    } catch (e: Exception) {
                        if (isRunning) Log.e(TAG, "Accept error", e)
                        null
                    } ?: continue
                    
                    handleRequest(socket)
                }
            } catch (e: IOException) {
                Log.e(TAG, "Server fatal error", e)
            } finally {
                isRunning = false
            }
        }.start()
    }

    fun stop() {
        isRunning = false
        stopTtsStream()
        clearPrefetchCache()
        try {
            serverSocket?.close()
        } catch (e: IOException) {
            Log.e(TAG, "Error closing server", e)
        }
    }

    fun getTtsUrl(text: String): String {
        val port = serverSocket?.localPort ?: return ""
        val ip = getLocalIpAddress() ?: "localhost"
        return "http://$ip:$port/tts.wav?text=${java.net.URLEncoder.encode(text, "UTF-8")}"
    }

    fun getFileUrl(filePath: String, chapterIndex: Int): String {
        val port = serverSocket?.localPort ?: return ""
        val ip = getLocalIpAddress() ?: "localhost"
        val ext = when {
            filePath.endsWith(".m4b", true) -> ".m4b"
            filePath.endsWith(".mp3", true) -> ".mp3"
            else -> ".mp4"
        }
        // Unique URL per chapter forces receiver to reload metadata/clipping
        return "http://$ip:$port/file$ext?ch=$chapterIndex&path=${java.net.URLEncoder.encode(filePath, "UTF-8")}"
    }

    fun getArtUrl(bookId: Long): String {
        val port = serverSocket?.localPort ?: return ""
        val ip = getLocalIpAddress() ?: "localhost"
        return "http://$ip:$port/art.png?id=$bookId"
    }

    private fun getLocalIpAddress(): String? {
        cachedIp?.let { return it }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        val ip = address.hostAddress
                        Log.d(TAG, "Detected local IP: $ip")
                        cachedIp = ip
                        return ip
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting IP", e)
        }
        return null
    }

    private fun handleRequest(socket: Socket) {
        Thread {
            try {
                socket.soTimeout = 30000 
                val inputStream = socket.getInputStream()
                val reader = inputStream.bufferedReader()
                
                val requestLine = try {
                    reader.readLine()
                } catch (e: Exception) {
                    null
                } ?: run {
                    socket.close()
                    return@Thread
                }
                
                val method = requestLine.substringBefore(" ")
                if (method != "GET" && method != "HEAD") {
                    socket.close()
                    return@Thread
                }
                
                Log.d(TAG, "Incoming $method request: $requestLine")

                val headers = mutableMapOf<String, String>()
                var headerLine = reader.readLine()
                while (!headerLine.isNullOrEmpty()) {
                    val split = headerLine.indexOf(':')
                    if (split != -1) {
                        headers[headerLine.substring(0, split).trim().lowercase()] = headerLine.substring(split + 1).trim()
                    }
                    headerLine = reader.readLine()
                }

                val output = socket.getOutputStream()
                val isHead = method == "HEAD"

                when {
                    requestLine.contains("/tts/stream") -> handleTtsStreamRequest(output, isHead)
                    requestLine.contains("/tts") -> handleTtsRequest(requestLine, output, isHead)
                    requestLine.contains("/file") -> handleFileRequest(requestLine, headers, output, isHead)
                    requestLine.contains("/art") -> handleArtRequest(requestLine, output, isHead)
                    requestLine.contains("/test") -> {
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nOK".toByteArray())
                    }
                    else -> {
                        Log.w(TAG, "Unknown endpoint: $requestLine")
                        output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                    }
                }
                
                output.flush()
                socket.close()
            } catch (e: Exception) {
                if (e !is IOException) Log.e(TAG, "Request handling error from ${socket.inetAddress}", e)
                try { socket.close() } catch (ex: Exception) {}
            }
        }.start()
    }

    private fun handleTtsRequest(requestLine: String, output: OutputStream, isHead: Boolean) {
        val textParam = requestLine.substringAfter("text=").substringBefore(" ")
        val decodedText = try { java.net.URLDecoder.decode(textParam, "UTF-8") } catch (e: Exception) { "" }

        Log.d(TAG, "TTS request: $decodedText")

        // Always resolve via the pre-cache so that HEAD and GET report the
        // exact same Content-Length. Cast receivers cache the HEAD length
        // and will truncate or stall if the GET body doesn't match.
        val pcmData = awaitOrSynthesize(decodedText)
        val totalLen = pcmData.size + 44 // 44 bytes for WAV header

        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Type: audio/wav\r\n".toByteArray())
        output.write("Content-Length: $totalLen\r\n".toByteArray())
        output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
        output.write("Accept-Ranges: none\r\n".toByteArray())
        output.write("Connection: close\r\n".toByteArray())
        output.write("\r\n".toByteArray())

        if (!isHead) {
            output.write(createWavHeader(pcmData.size))
            output.write(pcmData)
            output.flush()
        }
    }

    private fun handleTtsStreamRequest(output: OutputStream, isHead: Boolean) {
        if (isHead) {
            output.write("HTTP/1.1 200 OK\r\n".toByteArray())
            output.write("Content-Type: audio/wav\r\n".toByteArray())
            output.write("Transfer-Encoding: chunked\r\n".toByteArray())
            output.write("Accept-Ranges: none\r\n".toByteArray())
            output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
            output.write("Connection: keep-alive\r\n".toByteArray())
            output.write("\r\n".toByteArray())
            output.flush()
            return
        }

        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Type: audio/wav\r\n".toByteArray())
        output.write("Transfer-Encoding: chunked\r\n".toByteArray())
        output.write("Accept-Ranges: none\r\n".toByteArray())
        output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
        output.write("Connection: keep-alive\r\n".toByteArray())
        output.write("\r\n".toByteArray())

        val wavHeader = createStreamingWavHeader()
        if (!writeChunk(output, wavHeader)) return

        try {
            while (true) {
                val chunk = streamQueue.poll(5, TimeUnit.SECONDS)
                if (chunk == null) {
                    if (!streamActive) break
                    continue
                }
                if (chunk.isEmpty()) break
                if (!writeChunk(output, chunk)) break
            }
        } catch (e: IOException) {
            Log.d(TAG, "Stream client disconnected")
        } finally {
            try { writeEmptyChunk(output) } catch (_: Exception) {}
        }
    }

    private fun writeChunk(output: OutputStream, data: ByteArray): Boolean {
        return try {
            val sizeHex = Integer.toHexString(data.size)
            output.write("$sizeHex\r\n".toByteArray())
            output.write(data)
            output.write("\r\n".toByteArray())
            output.flush()
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun writeEmptyChunk(output: OutputStream) {
        output.write("0\r\n\r\n".toByteArray())
        output.flush()
    }

    private fun createStreamingWavHeader(): ByteArray {
        val header = ByteBuffer.allocate(44)
        header.order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(-1) // 0xFFFFFFFF — unknown total size for streaming
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1.toShort()) // PCM
        header.putShort(1.toShort()) // Mono
        header.putInt(24000)
        header.putInt(24000 * 1 * 16 / 8)
        header.putShort((1 * 16 / 8).toShort())
        header.putShort(16.toShort())
        header.put("data".toByteArray())
        header.putInt(-1) // 0xFFFFFFFF — unknown data size for streaming
        return header.array()
    }

    private fun handleArtRequest(requestLine: String, output: OutputStream, isHead: Boolean) {
        val idParam = requestLine.substringAfter("id=").substringBefore(" ")
        val bookId = idParam.toLongOrNull() ?: 0L
        
        Log.d(TAG, "Art request for book $bookId")
        
        var artworkBytes: ByteArray? = null
        var isJpeg = true
        
        // 1. Try to get it from memory first
        val abp = try { PlayerInstance.getInstance() } catch (e: Exception) { null }
        val activeBook = abp?.activeBook?.takeIf { it.audioBookId == bookId }
        
        if (activeBook != null) {
            val memArt = activeBook.albumArt
            if (memArt != null && memArt.isNotEmpty()) {
                artworkBytes = memArt
            } else if (activeBook.albumArtURL.isNotEmpty() && !activeBook.albumArtURL.startsWith("http")) {
                val file = File(activeBook.albumArtURL)
                if (file.exists()) {
                    artworkBytes = file.readBytes()
                    isJpeg = file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true)
                }
            }
        }
        
        // 2. Fallback to DB if missing or empty
        if (artworkBytes == null || artworkBytes.isEmpty()) {
            Log.d(TAG, "Art not in memory or file missing, fetching from DB for book $bookId")
            val db = AudioDatabase.getDatabase(context)
            // Use withContext instead of runBlocking if possible, but handleRequest is already in a Thread
            val bookAndFiles = runBlocking(Dispatchers.IO) { 
                db.getAudioBookDao().getAudioBookSync(bookId) 
            }
            val bookEntity = bookAndFiles?.book

            if (bookEntity != null) {
                if (bookEntity.image.isNotEmpty()) {
                    artworkBytes = bookEntity.image
                } else if (bookEntity.imageURL.isNotEmpty() && !bookEntity.imageURL.startsWith("http")) {
                    val file = File(bookEntity.imageURL)
                    if (file.exists()) {
                        artworkBytes = file.readBytes()
                        isJpeg = file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true)
                    }
                }
            }
        }

        // 3. Fallback to TTS cover cache (for ebook Cast sessions)
        if (artworkBytes == null || artworkBytes.isEmpty()) {
            if (bookId == ttsCoverId && ttsCoverBytes != null && ttsCoverBytes!!.isNotEmpty()) {
                artworkBytes = ttsCoverBytes
                isJpeg = false
            }
        }
        
        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
            Log.d(TAG, "Serving art for book $bookId, size=${artworkBytes.size}")
            output.write("HTTP/1.1 200 OK\r\n".toByteArray())
            output.write("Content-Type: ${if (isJpeg) "image/jpeg" else "image/png"}\r\n".toByteArray())
            output.write("Content-Length: ${artworkBytes.size}\r\n".toByteArray())
            output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
            output.write("\r\n".toByteArray())
            if (!isHead) {
                output.write(artworkBytes)
                output.flush()
            }
        } else {
            Log.w(TAG, "Art still not found for book $bookId")
            output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
        }
    }

    private fun handleFileRequest(requestLine: String, headers: Map<String, String>, output: OutputStream, isHead: Boolean) {
        val pathParam = requestLine.substringAfter("path=").substringBefore(" ")
        val decodedPath = java.net.URLDecoder.decode(pathParam, "UTF-8")
        val uri = Uri.parse(decodedPath)
        
        try {
            val (fileLength, contentType) = if (uri.scheme == "content") {
                val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IOException("Failed to open descriptor")
                val length = descriptor.length
                val type = context.contentResolver.getType(uri) ?: getMimeType(uri.lastPathSegment ?: "")
                descriptor.close()
                Pair(length, type)
            } else {
                val file = File(decodedPath)
                if (!file.exists()) throw IOException("File not found")
                Pair(file.length(), getMimeType(file.name))
            }

            val range = headers["range"]

            if (range != null && range.startsWith("bytes=")) {
                val ranges = range.substring(6).split("-")
                val start = ranges[0].toLongOrNull() ?: 0L
                val end = if (ranges.size > 1 && ranges[1].isNotEmpty()) ranges[1].toLong() else fileLength - 1
                val contentLength = end - start + 1

                output.write("HTTP/1.1 206 Partial Content\r\n".toByteArray())
                output.write("Content-Type: $contentType\r\n".toByteArray())
                output.write("Content-Length: $contentLength\r\n".toByteArray())
                output.write("Content-Range: bytes $start-$end/$fileLength\r\n".toByteArray())
                output.write("Accept-Ranges: bytes\r\n".toByteArray())
                output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
                output.write("Connection: keep-alive\r\n".toByteArray())
                output.write("\r\n".toByteArray())

                if (!isHead) {
                    val inputStream = if (uri.scheme == "content") {
                        context.contentResolver.openInputStream(uri) ?: throw IOException("Failed to open stream")
                    } else {
                        FileInputStream(File(decodedPath))
                    }
                    inputStream.use { stream ->
                        stream.skip(start)
                        val buffer = ByteArray(65536)
                        var remaining = contentLength
                        while (remaining > 0) {
                            val toRead = Math.min(buffer.size.toLong(), remaining).toInt()
                            val bytesRead = try { stream.read(buffer, 0, toRead) } catch (e: Exception) { -1 }
                            if (bytesRead <= 0) break
                            try {
                                output.write(buffer, 0, bytesRead)
                                remaining -= bytesRead
                            } catch (e: IOException) {
                                break
                            }
                        }
                    }
                }
            } else {
                output.write("HTTP/1.1 200 OK\r\n".toByteArray())
                output.write("Content-Type: $contentType\r\n".toByteArray())
                output.write("Content-Length: $fileLength\r\n".toByteArray())
                output.write("Accept-Ranges: bytes\r\n".toByteArray())
                output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
                output.write("Connection: keep-alive\r\n".toByteArray())
                output.write("\r\n".toByteArray())
                
                if (!isHead) {
                    val inputStream = if (uri.scheme == "content") {
                        context.contentResolver.openInputStream(uri) ?: throw IOException("Failed to open stream")
                    } else {
                        FileInputStream(File(decodedPath))
                    }
                    inputStream.use { stream ->
                        val buffer = ByteArray(65536)
                        var bytesRead: Int
                        while (true) {
                            bytesRead = try { stream.read(buffer) } catch (e: Exception) { -1 }
                            if (bytesRead == -1) break
                            try {
                                output.write(buffer, 0, bytesRead)
                            } catch (e: IOException) {
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (e !is IOException) Log.e(TAG, "Error serving file: $decodedPath", e)
            output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
        }
    }

    private fun synthesizeToPcm(text: String, temperature: Float, lsdSteps: Int): ByteArray {
        // lsdSteps must be >= 1 (the C++ flow loop is `for j in 0..<lsdSteps`,
        // so lsdSteps=0 leaves x as random noise — that was the original
        // "garbled audio on cast" bug).
        val steps = lsdSteps.coerceAtLeast(1)
        val buffer = ttsManager.synthesizeAudioChunk(text, temperature, steps) ?: return ByteArray(0)
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    /**
     * Begin synthesizing all sentences in order on a background coroutine.
     * Returns immediately. The HTTP handler will await the matching
     * deferred when the cast receiver requests each sentence's URL, so
     * playback never has to wait on synthesis if the synthesizer can keep
     * pace with the cast receiver.
     */
    fun precacheSentences(sentences: List<String>) {
        synchronized(cacheLock) {
            pcmCache.values.forEach { if (!it.isCompleted) it.complete(ByteArray(0)) }
            pcmCache.clear()
            sentences.forEach { s -> pcmCache.getOrPut(s) { CompletableDeferred() } }
        }

        prefetchJob?.cancel()
        prefetchJob = prefetchScope.launch {
            for (sentence in sentences) {
                if (!isActive) break
                val deferred = synchronized(cacheLock) { pcmCache[sentence] } ?: continue
                if (deferred.isCompleted) continue
                val pcm = try {
                    synthesizeToPcm(sentence, 0.7f, 1)
                } catch (e: Exception) {
                    Log.e(TAG, "Pre-cache synthesis failed", e)
                    ByteArray(0)
                }
                deferred.complete(pcm)
            }
        }
    }

    private fun clearPrefetchCache() {
        prefetchJob?.cancel()
        prefetchJob = null
        synchronized(cacheLock) {
            pcmCache.values.forEach { if (!it.isCompleted) it.complete(ByteArray(0)) }
            pcmCache.clear()
        }
    }

    /**
     * Start synthesizing [sentences] in order on a background coroutine and
     * feeding the PCM into [streamQueue]. The HTTP handler at /tts/stream
     * drains the queue and writes each chunk to the Cast receiver over a
     * single persistent connection, eliminating inter-sentence gaps.
     *
     * @param onSentence Called on an arbitrary thread just before each
     *   sentence's PCM is enqueued. Receives (text, pcmByteSize). Use this
     *   to build a byte-offset timeline for position-based UI sync.
     */
    fun startTtsStream(
        sentences: List<String>,
        temperature: Float = 0.7f,
        lsdSteps: Int = 1,
        onSentence: ((String, Int) -> Unit)? = null,
        onComplete: (() -> Unit)? = null
    ) {
        stopTtsStream()
        streamQueue.clear()
        streamActive = true

        val myGeneration = ++streamGeneration
        streamJob = streamScope.launch {
            try {
                for (sentence in sentences) {
                    if (!isActive || !streamActive || myGeneration != streamGeneration) break
                    val pcm = synthesizeToPcm(sentence, temperature, lsdSteps)
                    if (pcm.isNotEmpty() && streamActive && myGeneration == streamGeneration) {
                        onSentence?.invoke(sentence, pcm.size)
                        streamQueue.put(pcm)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Stream synthesis error", e)
            } finally {
                if (myGeneration == streamGeneration) {
                    streamQueue.put(ByteArray(0))
                    streamActive = false
                    onComplete?.invoke()
                }
            }
        }
    }

    fun stopTtsStream() {
        streamActive = false
        streamJob?.cancel()
        streamJob = null
        streamQueue.clear()
        streamQueue.put(ByteArray(0)) // Unblock any poll() waiting in the HTTP handler
    }

    fun getTtsStreamUrl(): String {
        val port = serverSocket?.localPort ?: return ""
        val ip = getLocalIpAddress() ?: "localhost"
        return "http://$ip:$port/tts/stream"
    }

    fun setTtsCoverArt(bookId: Long, imageBytes: ByteArray) {
        ttsCoverId = bookId
        ttsCoverBytes = imageBytes
    }

    private fun awaitOrSynthesize(text: String): ByteArray {
        val deferred = synchronized(cacheLock) { pcmCache[text] }
        return if (deferred != null) {
            runBlocking(Dispatchers.IO) { deferred.await() }
        } else {
            synthesizeToPcm(text, 0.7f, 1)
        }
    }

    private fun createWavHeader(pcmDataSize: Int): ByteArray {
        val totalDataLen = pcmDataSize + 36
        val header = ByteBuffer.allocate(44)
        header.order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(totalDataLen)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1.toShort()) // PCM
        header.putShort(1.toShort()) // Mono
        header.putInt(24000) // Sample Rate
        header.putInt(24000 * 1 * 16 / 8) // Byte Rate: SampleRate * Channels * BitsPerSample / 8
        header.putShort((1 * 16 / 8).toShort()) // Block Align: Channels * BitsPerSample / 8
        header.putShort(16.toShort()) // Bits per Sample
        header.put("data".toByteArray())
        header.putInt(pcmDataSize)
        return header.array()
    }

    private fun getMimeType(fileName: String): String {
        return when {
            fileName.endsWith(".mp3", true) -> "audio/mpeg"
            fileName.endsWith(".m4a", true) || fileName.endsWith(".m4b", true) -> "audio/mp4"
            fileName.endsWith(".wav", true) -> "audio/wav"
            else -> "audio/*"
        }
    }
}
