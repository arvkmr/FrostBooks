package com.krossreg.frostbooksplayer.core.cast

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.example.pocket_tts_engine.PocketTtsManager
import java.io.File
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.WritableByteChannel
import java.nio.ByteOrder
import java.net.NetworkInterface
import java.net.Inet4Address
import java.net.InetAddress
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.db.AudioDatabase
import androidx.media3.common.Format
import androidx.media3.muxer.FragmentedMp4Muxer
import androidx.media3.muxer.BufferInfo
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

class MediaCastServer(private val context: Context) {
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var isRunning = false
    private val ttsManager = PocketTtsManager.getInstance(context)
    private val pcmCache = mutableMapOf<String, CompletableDeferred<ByteArray>>()
    private val cacheLock = Any()
    private val prefetchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var prefetchJob: Job? = null
    private val accessToken = UUID.randomUUID().toString()
    @Volatile private var requestExecutor: ThreadPoolExecutor? = null

    /**
     * Large M4B files are not reliably progressive: several Cast receivers close
     * the connection after discovering their MP4 index at the end of the file.
     * HLS lets the receiver begin with a small, independently playable AAC
     * segment instead. Tokens keep SAF URIs out of the playlist and make its
     * size independent of the source URI length.
     */
    private data class HlsSession(
        val path: String,
        val startMs: Long,
        val durationMs: Long,
        @Volatile var initializationSegment: ByteArray? = null
    )
    private val hlsSessions = ConcurrentHashMap<String, HlsSession>()

    /**
     * Opaque tokens for the direct `/file` endpoint. The receiver is handed a token, never a
     * path. The endpoint previously opened whatever `?path=` it was given, so the access token
     * -- which travels in cleartext HTTP URLs and is therefore visible to anything on the
     * network path and to the receiver itself -- was enough to read any file this app can read,
     * including its own database and SharedPreferences. The HLS endpoints already resolved
     * server-side sessions; this brings direct playback in line with them.
     *
     * Tokens are stable per path rather than minted per call: a receiver holds one `/file` URL
     * for a whole chapter and issues many range requests against it, so a rotating or evicted
     * token would break playback mid-stream. The map is bounded by the number of distinct files
     * in the books actually cast during a service lifetime, and is cleared in [stop].
     */
    private val fileTokensByPath = ConcurrentHashMap<String, String>()
    private val filePathsByToken = ConcurrentHashMap<String, String>()

    /** Address the listening socket is currently bound to; null means the wildcard address. */
    @Volatile private var boundIp: String? = null
    private val bindLock = Any()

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
        private const val HLS_SEGMENT_MS = 6_000L
        private const val FMP4_FRAGMENT_MS = 2_000L
        private val AAC_SAMPLE_RATES = intArrayOf(
            96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000,
            22_050, 16_000, 12_000, 11_025, 8_000, 7_350
        )
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        val threadNumber = AtomicInteger(0)
        requestExecutor = ThreadPoolExecutor(
            2,
            4,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(32),
            { runnable -> Thread(runnable, "media-cast-http-${threadNumber.incrementAndGet()}") },
        )
        Thread {
            try {
                // Bind to the LAN interface rather than every interface. On 0.0.0.0 the socket
                // also listened on cellular, VPN and tethering interfaces, exposing the media
                // endpoints far beyond the network the receiver is actually on. Falling back to
                // the wildcard keeps casting working when no LAN address can be resolved yet
                // (the service can start before Wi-Fi associates); rebindIfLanAddressChanged()
                // moves onto a real LAN address as soon as one appears.
                val lanIp = getLocalIpAddress()
                val socket = openServerSocket(lanIp)
                if (!isRunning) {
                    socket.close()
                    return@Thread
                }
                serverSocket = socket
                boundIp = lanIp
                val port = socket.localPort
                Log.d(TAG, "Server started on ${lanIp ?: "0.0.0.0 (no LAN address)"}:$port")
                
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
                serverSocket = null
            }
        }.start()
    }

    fun stop() {
        isRunning = false
        stopTtsStream()
        clearPrefetchCache()
        requestExecutor?.shutdownNow()
        requestExecutor = null
        // Nothing may stay resolvable once the server is down: a later session mints new tokens.
        hlsSessions.clear()
        fileTokensByPath.clear()
        filePathsByToken.clear()
        // Under bindLock so a rebind in flight cannot publish a replacement socket after this
        // teardown has run and leave it bound with nothing left to close it.
        synchronized(bindLock) {
            try {
                serverSocket?.close()
            } catch (e: IOException) {
                Log.e(TAG, "Error closing server", e)
            } finally {
                serverSocket = null
                boundIp = null
            }
        }
    }

    /** True only after the HTTP socket is bound and able to accept a receiver request. */
    fun isReady(): Boolean = isRunning && (serverSocket?.let { it.isBound && !it.isClosed } == true)

    fun getTtsUrl(text: String): String {
        val base = endpointBase() ?: return ""
        val encodedText = java.net.URLEncoder.encode(text, "UTF-8")
        return "$base/tts.wav?text=$encodedText&auth=$accessToken"
    }

    fun getFileUrl(filePath: String, chapterIndex: Int): String {
        if (filePath.isBlank()) return ""
        val base = endpointBase() ?: return ""
        val ext = when {
            filePath.endsWith(".m4b", true) -> ".m4b"
            filePath.endsWith(".mp3", true) -> ".mp3"
            else -> ".mp4"
        }
        // The path is registered server-side and referenced by token; `ch` still varies per
        // chapter so the receiver reloads metadata/clipping instead of reusing its cached item.
        return "$base/file$ext?ch=$chapterIndex&token=${tokenForFile(filePath)}&auth=$accessToken"
    }

    fun getHlsUrl(filePath: String, startMs: Long, durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val base = endpointBase() ?: return ""
        val token = UUID.randomUUID().toString()
        // A new token is generated for each seek/load; keep the server bounded
        // when users skip around a long book for an extended session.
        if (hlsSessions.size > 128) {
            hlsSessions.keys.take(32).forEach(hlsSessions::remove)
        }
        hlsSessions[token] = HlsSession(filePath, startMs.coerceAtLeast(0), durationMs)
        return "$base/hls/playlist.m3u8?token=$token&auth=$accessToken"
    }

    fun getFmp4StreamUrl(filePath: String, startMs: Long, durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val base = endpointBase() ?: return ""
        val token = UUID.randomUUID().toString()
        if (hlsSessions.size > 128) hlsSessions.keys.take(32).forEach(hlsSessions::remove)
        hlsSessions[token] = HlsSession(filePath, startMs.coerceAtLeast(0), durationMs)
        return "$base/fmp4/stream.mp4?token=$token&auth=$accessToken"
    }

    fun getArtUrl(bookId: Long): String {
        val base = endpointBase() ?: return ""
        return "$base/art.png?id=$bookId&auth=$accessToken"
    }

    private fun openServerSocket(lanIp: String?): ServerSocket {
        val address = lanIp?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
        return if (address != null) {
            ServerSocket(0, 100, address)
        } else {
            ServerSocket(0, 100, InetAddress.getByName("0.0.0.0"))
        }
    }

    /**
     * Follows the device onto a new LAN address (a DHCP lease change, or Wi-Fi associating
     * after the service started). Binding to a single interface would otherwise strand the
     * server on a stale address, where the wildcard bind used to keep working.
     *
     * The accept loop re-reads [serverSocket] on every iteration, so publishing the new socket
     * *before* closing the old one hands it over without a window where the field is null --
     * the blocked accept() throws, the loop logs and continues, and the next iteration accepts
     * on the replacement.
     */
    private fun rebindIfLanAddressChanged(currentLanIp: String?) {
        if (!isRunning || currentLanIp == null || currentLanIp == boundIp) return
        synchronized(bindLock) {
            if (!isRunning || currentLanIp == boundIp) return
            val previous = serverSocket
            val replacement = try {
                openServerSocket(currentLanIp)
            } catch (e: IOException) {
                Log.w(TAG, "Could not rebind media server to $currentLanIp", e)
                return
            }
            if (!isRunning) {
                // stop() ran while the replacement was being opened.
                runCatching { replacement.close() }
                return
            }
            serverSocket = replacement
            boundIp = currentLanIp
            try {
                previous?.close()
            } catch (e: IOException) {
                Log.d(TAG, "Old media server socket already closed", e)
            }
            Log.d(TAG, "Media server rebound to $currentLanIp:${replacement.localPort}")
        }
    }

    /** `http://<lan-ip>:<port>` for the current binding, or null when the server is unusable. */
    private fun endpointBase(): String? {
        val lanIp = getLocalIpAddress() ?: return null
        rebindIfLanAddressChanged(lanIp)
        val port = serverSocket?.localPort ?: return null
        return "http://$lanIp:$port"
    }

    /**
     * Registers [path] for the direct-file endpoint and returns its opaque token, reusing the
     * token already issued for that path so a receiver's long-lived URL stays valid.
     */
    private fun tokenForFile(path: String): String =
        fileTokensByPath.computeIfAbsent(path) { registered ->
            UUID.randomUUID().toString().also { filePathsByToken[it] = registered }
        }

    private fun getLocalIpAddress(): String? {
        // A Cast receiver must be able to call *back* to this server. Picking the
        // first address from NetworkInterface can instead advertise a VPN, cellular,
        // or stale tethering address, leaving the receiver buffering forever. Prefer
        // an actual Wi-Fi/Ethernet LAN address each time a receiver URL is built so a
        // network switch is reflected in the next hand-off.
        val connectivity = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
        try {
            connectivity?.allNetworks?.forEach { network ->
                val capabilities = connectivity.getNetworkCapabilities(network) ?: return@forEach
                val isLan = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                if (!isLan) return@forEach

                val address = connectivity.getLinkProperties(network)?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                if (address != null) {
                    val ip = address.hostAddress
                    Log.d(TAG, "Using LAN IP: $ip")
                    return ip
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to obtain active LAN address", e)
        }

        // Conservative fallback for older/OEM network stacks that do not expose
        // LinkProperties correctly. Exclude virtual and point-to-point interfaces
        // so VPN and cellular addresses are not advertised to the receiver.
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback ||
                    networkInterface.isVirtual || networkInterface.isPointToPoint
                ) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address.isSiteLocalAddress && address is Inet4Address) {
                        val ip = address.hostAddress
                        Log.d(TAG, "Using fallback LAN IP: $ip")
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
        val executor = requestExecutor
        if (executor == null || executor.isShutdown) {
            try { socket.close() } catch (_: Exception) {}
            return
        }
        try {
            executor.execute { processRequest(socket) }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "Rejecting LAN request: bounded worker queue is full")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun processRequest(socket: Socket) {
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
                    return
                }
                
                val method = requestLine.substringBefore(" ")
                if (method != "GET" && method != "HEAD") {
                    socket.close()
                    return
                }
                
                Log.d(TAG, "Incoming $method request: ${requestLine.substringBefore('?')}")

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

                if (requestParameter(requestLine, "auth") != accessToken) {
                    Log.w(TAG, "Rejected unauthenticated LAN request from ${socket.inetAddress}")
                    output.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    socket.close()
                    return
                }

                // Routing matches the request *path*, never a substring of the whole request
                // line -- see CastRequestRouting for why.
                when (CastRequestRouting.endpointOf(requestLine)) {
                    CastRequestRouting.Endpoint.TTS_STREAM -> handleTtsStreamRequest(output, isHead)
                    CastRequestRouting.Endpoint.TTS -> handleTtsRequest(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.FMP4_STREAM -> handleFmp4Stream(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.HLS_INIT -> handleHlsInit(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.HLS_PLAYLIST -> handleHlsPlaylist(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.HLS_SEGMENT -> handleHlsSegment(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.FILE -> handleFileRequest(requestLine, headers, output, isHead)
                    CastRequestRouting.Endpoint.ART -> handleArtRequest(requestLine, output, isHead)
                    CastRequestRouting.Endpoint.TEST -> {
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\nOK".toByteArray())
                    }
                    CastRequestRouting.Endpoint.UNKNOWN -> {
                        Log.w(TAG, "Unknown endpoint: ${CastRequestRouting.pathOf(requestLine)}")
                        output.write("HTTP/1.1 404 Not Found\r\n\r\n".toByteArray())
                    }
                }
                
                output.flush()
                socket.close()
            } catch (e: Exception) {
                if (e !is IOException) Log.e(TAG, "Request handling error from ${socket.inetAddress}", e)
                try { socket.close() } catch (ex: Exception) {}
            }
    }

    private fun handleTtsRequest(requestLine: String, output: OutputStream, isHead: Boolean) {
        val decodedText = requestParameter(requestLine, "text").orEmpty()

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
        header.putShort(PocketTtsManager.PCM_CHANNEL_COUNT.toShort())
        header.putInt(PocketTtsManager.PCM_SAMPLE_RATE_HZ)
        header.putInt(
            PocketTtsManager.PCM_SAMPLE_RATE_HZ *
                PocketTtsManager.PCM_CHANNEL_COUNT *
                PocketTtsManager.PCM_BYTES_PER_SAMPLE
        )
        header.putShort(
            (PocketTtsManager.PCM_CHANNEL_COUNT * PocketTtsManager.PCM_BYTES_PER_SAMPLE).toShort()
        )
        header.putShort((PocketTtsManager.PCM_BYTES_PER_SAMPLE * 8).toShort())
        header.put("data".toByteArray())
        header.putInt(-1) // 0xFFFFFFFF — unknown data size for streaming
        return header.array()
    }

    private fun handleArtRequest(requestLine: String, output: OutputStream, isHead: Boolean) {
        val bookId = requestParameter(requestLine, "id")?.toLongOrNull() ?: 0L
        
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
        // Only media this app registered through getFileUrl() is resolvable. The endpoint used
        // to open whatever `?path=` it was handed, which made the access token alone enough to
        // read any file the app can read.
        val mediaPath = requestParameter(requestLine, "token")?.let(filePathsByToken::get)
        if (mediaPath == null) {
            Log.w(TAG, "Rejected /file request carrying an unknown media token")
            output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val uri = Uri.parse(mediaPath)
        var responseStarted = false

        try {
            val source = describeMedia(uri, mediaPath)
            val rangeHeader = headers["range"]
            val range = rangeHeader?.let { parseByteRange(it, source.length) }
            if (rangeHeader != null && range == null) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\n".toByteArray())
                output.write("Content-Range: bytes */${source.length}\r\n".toByteArray())
                output.write("Connection: close\r\n\r\n".toByteArray())
                return
            }

            val start = range?.start ?: 0L
            val end = range?.endInclusive ?: source.length - 1
            val contentLength = end - start + 1
            output.write(if (range == null) "HTTP/1.1 200 OK\r\n".toByteArray() else "HTTP/1.1 206 Partial Content\r\n".toByteArray())
            output.write("Content-Type: ${source.contentType}\r\n".toByteArray())
            output.write("Content-Length: $contentLength\r\n".toByteArray())
            if (range != null) output.write("Content-Range: bytes $start-$end/${source.length}\r\n".toByteArray())
            output.write("Accept-Ranges: bytes\r\n".toByteArray())
            output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
            // Requests are handled one per socket, so advertising keep-alive is
            // misleading and can make some receivers wait for a reused connection.
            output.write("Connection: close\r\n\r\n".toByteArray())
            responseStarted = true

            if (!isHead) streamRange(source, start, contentLength, output)
        } catch (e: Exception) {
            Log.w(TAG, "Error streaming file: $mediaPath", e)
            if (!responseStarted) output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    /** Metadata for a file served through the LAN media endpoint. */
    private data class MediaSource(
        val uri: Uri,
        val file: File?,
        val length: Long,
        val contentType: String
    )

    private data class ByteRange(val start: Long, val endInclusive: Long)

    /** Holds the backing descriptor open while its seekable stream is in use. */
    private class SeekableMediaInput(
        val stream: FileInputStream,
        private val descriptor: AssetFileDescriptor? = null
    ) : Closeable {
        override fun close() {
            try {
                stream.close()
            } finally {
                descriptor?.close()
            }
        }
    }

    private fun describeMedia(uri: Uri, decodedPath: String): MediaSource {
        if (uri.scheme != "content") {
            val file = File(decodedPath)
            if (!file.exists() || !file.isFile) throw IOException("File not found")
            return MediaSource(uri, file, file.length(), getMimeType(file.name))
        }

        val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw IOException("Could not open media descriptor")
        val length = try {
            descriptor.length.takeIf { it >= 0 }
                ?: (descriptor.parcelFileDescriptor.statSize - descriptor.startOffset).takeIf { it >= 0 }
                ?: queryContentLength(uri)
                ?: throw IOException("Media provider did not report a file length")
        } finally {
            descriptor.close()
        }
        return MediaSource(
            uri = uri,
            file = null,
            length = length,
            contentType = context.contentResolver.getType(uri) ?: getMimeType(uri.lastPathSegment ?: "")
        )
    }

    private fun queryContentLength(uri: Uri): Long? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else null
        }
    } catch (e: Exception) {
        Log.d(TAG, "Could not query content length for $uri", e)
        null
    }

    /**
     * Opens at [offset] through a file descriptor rather than InputStream.skip().
     * `skip()` can be linear for SAF providers; when Cast or Sonos asks for a deep
     * M4B byte range that turns a seek into a 20–30 second stall.
     */
    private fun openMediaAt(source: MediaSource, offset: Long): SeekableMediaInput {
        source.file?.let { file ->
            val stream = FileInputStream(file)
            stream.channel.position(offset)
            return SeekableMediaInput(stream)
        }

        val descriptor = context.contentResolver.openAssetFileDescriptor(source.uri, "r")
            ?: throw IOException("Could not reopen media descriptor")
        try {
            val stream = FileInputStream(descriptor.fileDescriptor)
            stream.channel.position(descriptor.startOffset + offset)
            return SeekableMediaInput(stream, descriptor)
        } catch (e: Exception) {
            descriptor.close()
            throw IOException("Media provider does not support random access", e)
        }
    }

    private fun streamRange(source: MediaSource, offset: Long, byteCount: Long, output: OutputStream) {
        openMediaAt(source, offset).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = byteCount
            while (remaining > 0) {
                val read = input.stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw IOException("Unexpected end of media stream")
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    /** Supports the single byte-range form used by Google Cast and Sonos. */
    private fun parseByteRange(header: String, length: Long): ByteRange? {
        if (!header.startsWith("bytes=") || length <= 0) return null
        val spec = header.removePrefix("bytes=").trim()
        if (spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null

        val first = spec.substring(0, dash).trim()
        val last = spec.substring(dash + 1).trim()
        return if (first.isEmpty()) {
            val suffixLength = last.toLongOrNull() ?: return null
            if (suffixLength <= 0) return null
            val start = (length - suffixLength).coerceAtLeast(0)
            ByteRange(start, length - 1)
        } else {
            val start = first.toLongOrNull() ?: return null
            if (start !in 0 until length) return null
            val end = if (last.isEmpty()) length - 1 else (last.toLongOrNull() ?: return null).coerceAtMost(length - 1)
            if (end < start) null else ByteRange(start, end)
        }
    }

    private fun requestParameter(requestLine: String, name: String): String? {
        val query = requestLine.substringAfter('?', "").substringBefore(' ')
        return query.split('&').firstOrNull { it.substringBefore('=') == name }
            ?.substringAfter('=', "")?.let { java.net.URLDecoder.decode(it, "UTF-8") }
    }

    private fun handleFmp4Stream(requestLine: String, output: OutputStream, isHead: Boolean) {
        val session = requestParameter(requestLine, "token")?.let(hlsSessions::get)
        if (session == null) {
            output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }

        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Type: audio/mp4\r\n".toByteArray())
        output.write("Transfer-Encoding: chunked\r\n".toByteArray())
        output.write("Accept-Ranges: none\r\n".toByteArray())
        output.write("Access-Control-Allow-Origin: *\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.flush()
        if (isHead) return

        val channel = HttpChunkedChannel(output)
        try {
            streamFragmentedMp4(session, channel)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to stream fragmented MP4", e)
        } finally {
            channel.close()
        }
    }

    /**
     * Remuxes the requested AAC window through one Media3 muxer directly into
     * the HTTP response. One muxer means one initialization, monotonically
     * increasing fragment sequence, and a continuous decode timeline.
     */
    private fun streamFragmentedMp4(session: HlsSession, output: WritableByteChannel) {
        val extractor = MediaExtractor()
        try {
            if (session.path.startsWith("content:")) {
                extractor.setDataSource(context, Uri.parse(session.path), null)
            } else {
                extractor.setDataSource(session.path)
            }
            val sourceTrack = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/mp4a") == true
            } ?: throw IOException("M4B does not contain AAC audio")
            val sourceFormat = extractor.getTrackFormat(sourceTrack)
            val sampleRate = sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mimeType = sourceFormat.getString(MediaFormat.KEY_MIME)
                ?: throw IOException("Audio MIME type missing")
            val initializationData = sourceFormat.getByteBuffer("csd-0")?.duplicate()?.let { csd ->
                ByteArray(csd.remaining()).also { csd.get(it) }
            } ?: throw IOException("AAC codec configuration missing")

            val muxer = FragmentedMp4Muxer.Builder(output)
                .setFragmentDurationMs(FMP4_FRAGMENT_MS)
                .build()
            val outputTrack = muxer.addTrack(
                Format.Builder()
                    .setSampleMimeType(mimeType)
                    .setSampleRate(sampleRate)
                    .setChannelCount(channelCount)
                    .setInitializationData(listOf(initializationData))
                    .build()
            )
            extractor.selectTrack(sourceTrack)
            val startUs = session.startMs * 1000
            val endUs = (session.startMs + session.durationMs) * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val sampleBuffer = ByteBuffer.allocate(256 * 1024)
            try {
                while (true) {
                    val sampleTimeUs = extractor.sampleTime
                    if (sampleTimeUs < 0 || sampleTimeUs >= endUs) break
                    val sampleSize = extractor.readSampleData(sampleBuffer, 0)
                    if (sampleSize < 0) break
                    if (sampleTimeUs >= startUs) {
                        sampleBuffer.position(0)
                        sampleBuffer.limit(sampleSize)
                        muxer.writeSampleData(
                            outputTrack,
                            sampleBuffer,
                            BufferInfo(sampleTimeUs - startUs, sampleSize, extractor.sampleFlags)
                        )
                    }
                    sampleBuffer.clear()
                    extractor.advance()
                }
            } finally {
                muxer.close()
            }
        } finally {
            extractor.release()
        }
    }

    private class HttpChunkedChannel(private val output: OutputStream) : WritableByteChannel {
        @Volatile private var open = true

        override fun isOpen(): Boolean = open

        override fun write(source: ByteBuffer): Int {
            if (!open) throw IOException("HTTP stream is closed")
            val byteCount = source.remaining()
            if (byteCount == 0) return 0
            output.write(Integer.toHexString(byteCount).toByteArray())
            output.write("\r\n".toByteArray())
            val buffer = ByteArray(minOf(64 * 1024, byteCount))
            while (source.hasRemaining()) {
                val count = minOf(buffer.size, source.remaining())
                source.get(buffer, 0, count)
                output.write(buffer, 0, count)
            }
            output.write("\r\n".toByteArray())
            output.flush()
            return byteCount
        }

        override fun close() {
            if (!open) return
            open = false
            try {
                output.write("0\r\n\r\n".toByteArray())
                output.flush()
            } catch (_: IOException) {
                // Receiver disconnects are normal when skipping or stopping.
            }
        }
    }

    private fun handleHlsPlaylist(requestLine: String, output: OutputStream, isHead: Boolean) {
        val token = requestParameter(requestLine, "token")
        val session = token?.let(hlsSessions::get)
        if (session == null) {
            output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val segmentMs = HLS_SEGMENT_MS
        val count = ceil(session.durationMs.toDouble() / segmentMs).toInt().coerceAtLeast(1)
        val body = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:").append(ceil(segmentMs / 1000.0).toInt()).append('\n')
            append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
            append("#EXT-X-INDEPENDENT-SEGMENTS\n")
            repeat(count) { sequence ->
                val duration = minOf(segmentMs, session.durationMs - sequence * segmentMs) / 1000.0
                append("#EXTINF:").append("%.3f".format(java.util.Locale.US, duration)).append(",\n")
                append("/hls/segment.aac?token=").append(token)
                    .append("&seq=").append(sequence)
                    .append("&auth=").append(accessToken).append('\n')
            }
            append("#EXT-X-ENDLIST\n")
        }.toByteArray()
        writeStaticResponse(output, "application/vnd.apple.mpegurl", body, isHead)
    }

    private fun handleHlsInit(requestLine: String, output: OutputStream, isHead: Boolean) {
        val session = requestParameter(requestLine, "token")?.let(hlsSessions::get)
        if (session == null) {
            output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        try {
            val init = session.initializationSegment ?: createFmp4Fragment(
                session.path, session.startMs, minOf(HLS_SEGMENT_MS, session.durationMs), session.startMs
            ).first.also { session.initializationSegment = it }
            writeStaticResponse(output, "video/mp4", init, isHead)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create fMP4 initialization segment", e)
            output.write("HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\n\r\n".toByteArray())
        }
    }

    private fun handleHlsSegment(requestLine: String, output: OutputStream, isHead: Boolean) {
        val token = requestParameter(requestLine, "token")
        val session = token?.let(hlsSessions::get)
        val sequence = requestParameter(requestLine, "seq")?.toIntOrNull()
        if (session == null || sequence == null || sequence < 0 || sequence * HLS_SEGMENT_MS >= session.durationMs) {
            output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        try {
            val duration = minOf(HLS_SEGMENT_MS, session.durationMs - sequence * HLS_SEGMENT_MS)
            val data = createPackedAacSegment(
                session.path, session.startMs + sequence * HLS_SEGMENT_MS, duration
            )
            if (data.isEmpty()) throw IOException("No AAC samples in HLS segment")
            writeStaticResponse(output, "audio/aac", data, isHead)
        } catch (e: SocketException) {
            // The Cast receiver may cancel an in-flight segment request when its
            // route/session ends. That is a normal downstream disconnect, not a
            // media extraction failure, and the socket can no longer accept a 500.
            Log.d(TAG, "Receiver disconnected while sending HLS segment $sequence: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to create HLS segment $sequence", e)
            runCatching {
                output.write("HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\n\r\n".toByteArray())
            }
        }
    }

    private fun writeStaticResponse(output: OutputStream, type: String, data: ByteArray, isHead: Boolean) {
        output.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
        if (!isHead) output.write(data)
    }

    /** Extracts AAC access units from MP4 and prefixes each with an ADTS header. */
    private fun createPackedAacSegment(path: String, startMs: Long, durationMs: Long): ByteArray {
        val extractor = MediaExtractor()
        try {
            if (path.startsWith("content:")) extractor.setDataSource(context, Uri.parse(path), null)
            else extractor.setDataSource(path)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/mp4a") == true
            } ?: throw IOException("M4B does not contain AAC audio")
            val format = extractor.getTrackFormat(track)
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val frequencyIndex = AAC_SAMPLE_RATES.indexOf(sampleRate)
            if (frequencyIndex < 0 || channelCount !in 1..7) {
                throw IOException("Unsupported AAC format: $sampleRate Hz, $channelCount channels")
            }
            val sourceProfile = if (format.containsKey(MediaFormat.KEY_AAC_PROFILE)) {
                format.getInteger(MediaFormat.KEY_AAC_PROFILE)
            } else MediaCodecInfo.CodecProfileLevel.AACObjectLC
            // ADTS has a two-bit profile and cannot directly encode HE-AAC's
            // extension object types. HE/HEv2 use an AAC-LC core in ADTS.
            val adtsObjectType = when (sourceProfile) {
                MediaCodecInfo.CodecProfileLevel.AACObjectHE,
                MediaCodecInfo.CodecProfileLevel.AACObjectHE_PS -> MediaCodecInfo.CodecProfileLevel.AACObjectLC
                else -> sourceProfile.coerceIn(1, 4)
            }

            extractor.selectTrack(track)
            val startUs = startMs * 1000
            val endUs = (startMs + durationMs) * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val sample = ByteBuffer.allocate(256 * 1024)
            val output = ByteArrayOutputStream()
            while (true) {
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0 || sampleTimeUs >= endUs) break
                val size = extractor.readSampleData(sample, 0)
                if (size < 0) break
                if (sampleTimeUs >= startUs) {
                    output.write(createAdtsHeader(size, adtsObjectType, frequencyIndex, channelCount))
                    val bytes = ByteArray(size)
                    sample.position(0)
                    sample.limit(size)
                    sample.get(bytes)
                    output.write(bytes)
                }
                sample.clear()
                extractor.advance()
            }
            return output.toByteArray()
        } finally {
            extractor.release()
        }
    }

    private fun createAdtsHeader(
        payloadSize: Int,
        audioObjectType: Int,
        frequencyIndex: Int,
        channelCount: Int
    ): ByteArray {
        val frameLength = payloadSize + 7
        val profile = (audioObjectType - 1).coerceIn(0, 3)
        return byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(),
            ((profile shl 6) or (frequencyIndex shl 2) or (channelCount shr 2)).toByte(),
            (((channelCount and 3) shl 6) or (frameLength shr 11)).toByte(),
            ((frameLength shr 3) and 0xFF).toByte(),
            (((frameLength and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte()
        )
    }

    /**
     * Package a short AAC window as a standards-compliant fragmented MP4. The
     * Media3 muxer supplies the MP4 tables and codec configuration; this avoids
     * the hand-written MPEG-TS packets the Cast receiver rejected.
     *
     * Returns the HLS initialization segment and the media fragment separately.
     */
    private fun createFmp4Fragment(
        path: String,
        startMs: Long,
        durationMs: Long,
        timelineOriginMs: Long
    ): Pair<ByteArray, ByteArray> {
        val extractor = MediaExtractor()
        try {
            if (path.startsWith("content:")) extractor.setDataSource(context, Uri.parse(path), null) else extractor.setDataSource(path)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/mp4a") == true
            } ?: throw IOException("M4B does not contain AAC audio")
            val sourceFormat = extractor.getTrackFormat(track)
            val sampleRate = sourceFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = sourceFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val mimeType = sourceFormat.getString(MediaFormat.KEY_MIME) ?: throw IOException("Audio MIME type missing")
            val initializationData = sourceFormat.getByteBuffer("csd-0")?.let { buffer ->
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            } ?: throw IOException("AAC codec configuration missing")
            extractor.selectTrack(track)
            val startUs = startMs * 1000
            val endUs = (startMs + durationMs) * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val output = ByteArrayOutputStream()
            val muxer = FragmentedMp4Muxer.Builder(Channels.newChannel(output))
                .setFragmentDurationMs(HLS_SEGMENT_MS)
                .build()
            val outputTrack = muxer.addTrack(
                Format.Builder()
                    .setSampleMimeType(mimeType)
                    .setSampleRate(sampleRate)
                    .setChannelCount(channels)
                    .setInitializationData(listOf(initializationData))
                    .build()
            )
            val buffer = ByteBuffer.allocate(256 * 1024)
            try {
                while (true) {
                    val timeUs = extractor.sampleTime
                    if (timeUs < 0 || timeUs >= endUs) break
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    if (timeUs >= startUs) {
                        buffer.position(0)
                        buffer.limit(size)
                        muxer.writeSampleData(
                            outputTrack,
                            buffer,
                            BufferInfo(timeUs - timelineOriginMs * 1000, size, extractor.sampleFlags)
                        )
                    }
                    buffer.clear()
                    extractor.advance()
                }
            } finally {
                muxer.close()
            }
            return splitFmp4(output.toByteArray())
        } finally {
            extractor.release()
        }
    }

    private fun splitFmp4(file: ByteArray): Pair<ByteArray, ByteArray> {
        var offset = 0
        while (offset + 8 <= file.size) {
            val size = readIsoBoxSize(file, offset) ?: break
            if (size <= 0 || offset + size > file.size) break
            if (String(file, offset + 4, 4, Charsets.US_ASCII) == "moof") {
                return file.copyOfRange(0, offset) to file.copyOfRange(offset, file.size)
            }
            offset += size
        }
        throw IOException("Fragmented MP4 has no media fragment")
    }

    private fun readIsoBoxSize(data: ByteArray, offset: Int): Int? {
        val rawSize = ((data[offset].toLong() and 0xFF) shl 24) or ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or (data[offset + 3].toLong() and 0xFF)
        return when {
            rawSize in 8..Int.MAX_VALUE.toLong() -> rawSize.toInt()
            rawSize == 1L && offset + 16 <= data.size -> {
                val large = ByteBuffer.wrap(data, offset + 8, 8).long
                large.takeIf { it in 16..Int.MAX_VALUE.toLong() }?.toInt()
            }
            else -> null
        }
    }

    private fun synthesizeToPcm(text: String, temperature: Float, lsdSteps: Int): ByteArray {
        // lsdSteps must be >= 1 (the C++ flow loop is `for j in 0..<lsdSteps`,
        // so lsdSteps=0 leaves x as random noise — that was the original
        // "garbled audio on cast" bug).
        val steps = lsdSteps.coerceAtLeast(1)
        return ttsManager.synthesizeAudioChunk(text, temperature, steps) ?: ByteArray(0)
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
        val base = endpointBase() ?: return ""
        return "$base/tts/stream?auth=$accessToken"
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
        header.putShort(PocketTtsManager.PCM_CHANNEL_COUNT.toShort())
        header.putInt(PocketTtsManager.PCM_SAMPLE_RATE_HZ)
        header.putInt(
            PocketTtsManager.PCM_SAMPLE_RATE_HZ *
                PocketTtsManager.PCM_CHANNEL_COUNT *
                PocketTtsManager.PCM_BYTES_PER_SAMPLE
        )
        header.putShort(
            (PocketTtsManager.PCM_CHANNEL_COUNT * PocketTtsManager.PCM_BYTES_PER_SAMPLE).toShort()
        )
        header.putShort((PocketTtsManager.PCM_BYTES_PER_SAMPLE * 8).toShort())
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
