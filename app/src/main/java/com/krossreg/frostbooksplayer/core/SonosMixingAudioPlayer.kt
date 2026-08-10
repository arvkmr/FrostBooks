package com.krossreg.frostbooksplayer.core

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.MixingAudioPlayer
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.sonos.SonosTime
import com.vmichalak.sonoscontroller.SonosDevice
import com.vmichalak.sonoscontroller.exception.UPnPSonosControllerException
import com.vmichalak.sonoscontroller.model.PlayState
import com.vmichalak.sonoscontroller.model.TrackMetadata

/**
 * A [com.krossreg.frostbooksplayer.core.objects.MixingAudioPlayer] that streams the current audiobook to a Sonos speaker
 * and turns the local Player UI into a remote control.
 *
 * Structurally modelled on [CastMixingAudioPlayer], but where Cast exposes a
 * Media3 [androidx.media3.cast.CastPlayer] with a real playlist, Sonos only
 * accepts a single HTTP URI per [SonosDevice.playUri] call and has **no notion
 * of a chapter boundary** — the embedded [com.krossreg.frostbooksplayer.core.cast.MediaCastServer]
 * serves the *whole* physical file. So this class:
 *  - serves each chapter's physical file over HTTP (Sonos can't read local files),
 *  - seeks to the chapter's [com.krossreg.frostbooksplayer.core.objects.AudioFile.startTimeMs] offset, and
 *  - polls the device to detect a chapter's virtual end and advance manually
 *    (a cheap in-file `seek` when the next chapter shares the M4B, a fresh
 *    `playUri` when it's a different physical file).
 *
 * Every [SonosDevice] call is blocking OkHttp SOAP I/O, so commands run on a
 * dedicated transport thread. They must never block the ExoPlayer looper.
 */
class SonosMixingAudioPlayer(
    private val context: Context,
    private val device: SonosDevice,
) : MixingAudioPlayer {

    companion object {
        private const val TAG = "SonosMixingPlayer"
        private const val POLL_INTERVAL_MS = 1000L
        // How close (in seconds) to a chapter's end counts as "finished".
        private const val CHAPTER_END_EPSILON = 0.5f
        // Consecutive SOAP failures before we declare the connection lost.
        private const val MAX_CONSECUTIVE_ERRORS = 3
        private const val URL_RETRY_ATTEMPTS = 12
        private const val URL_RETRY_DELAY_MS = 150L
        // Polls to wait for a resume/load to actually start before reloading.
        private const val RESUME_GRACE_POLLS = 3
        // If the device STOPs within this many seconds of a chapter's end, treat
        // it as a natural chapter end rather than a dropped stream.
        private const val STOPPED_END_TOLERANCE = 3f
        // Reload attempts before giving up and falling back to local playback.
        private const val MAX_RELOAD_ATTEMPTS = 2
        private const val PAUSE_RETRY_ATTEMPTS = 20
        private const val PAUSE_RETRY_DELAY_MS = 150L
        // A Sonos coordinator can temporarily make AVTransport read-only while
        // another source is active. Selecting a Sonos route is an explicit
        // takeover request, so stop that source and wait briefly for STOPPED
        // before replacing its URI.
        private const val TAKEOVER_STOP_ATTEMPTS = 15
        private const val TAKEOVER_STOP_DELAY_MS = 150L
    }

    private val transportThread = HandlerThread("SonosTransport").apply { start() }
    private val cmdHandler = Handler(transportThread.looper)
    private val callbackHandler = Handler(Looper.getMainLooper())
    private var transportDevice: SonosDevice = device
    private var transportCoordinatorResolved = false

    private val mTrackList = mutableListOf<AudioFile>()
    private var currentIndex = 0

    // What we want the device to be doing, decoupled from what it has loaded —
    // AudioBookPlayer issues seekToFile()/seekTo() before play(), and playUri()
    // would otherwise auto-start playback prematurely.
    private var pendingPositionSec = 0f

    // What the device currently has loaded (so play() can resume vs reload).
    private var loadedIndex = -1
    private var loadedPath: String? = null
    // Absolute position zero on an HLS receiver is the offset used to build the
    // current playlist, not necessarily the start of the logical chapter.
    private var hlsTimelineOriginRelativeSec = 0f

    // Relative chapter seconds we expect to be at; masks seek/buffer jitter in
    // currentPlayTime, like CastMixingAudioPlayer.targetPosition.
    private var targetPosition: Float? = 0f

    private var mCachedPositionMs: Long = 0
    private var isPlayingReported = false
    private var consecutiveErrors = 0
    private var poller: Runnable? = null
    private var lastLoggedRemoteState: PlayState? = null

    // Resume/load verification: after issuing play()/playUri we expect the device
    // to actually be PLAYING within a few polls. If not, the stream URI was likely
    // dropped (long pause) or our LAN server was torn down — reconnect & reload.
    private var awaitingResume = false
    private var resumeTargetSec = 0f
    private var resumeGracePolls = 0
    private var reloadAttempts = 0
    // Last position observed while genuinely PLAYING — distinguishes a chapter
    // that ended (STOP near the end) from a stream that died mid-chapter.
    private var lastProgressRelative = 0f

    private var cachedVolume = 1f
    private var transportCommandGeneration = 0

    /** Invoked (on the main thread) when the speaker becomes unreachable so the
     *  owner can fall back to local playback. Set by [AudioBookPlayer]. */
    var onConnectionLost: (() -> Unit)? = null

    override var state: State = State.READY_TO_PLAY

    override var mEventListener: MixingAudioPlayer.EventListener? = null

    override var volume: Float
        get() = cachedVolume
        set(value) {
            val target = (value.coerceIn(0f, 1f) * 100).toInt()
            // Avoid spamming the speaker on tiny ducking deltas.
            if (kotlin.math.abs(target - (cachedVolume * 100).toInt()) < 2) return
            cachedVolume = value.coerceIn(0f, 1f)
            cmdHandler.post { safeCall { device.volume = target } }
        }

    // Sonos cannot vary playback speed for a streamed URI — report 1x and ignore.
    override var playbackRate: Float
        get() = 1f
        set(_) { /* unsupported on Sonos */ }

    override val currentPlay: AudioFile?
        get() = mTrackList.getOrNull(currentIndex)

    override val currentPlayDuration: Float
        get() = currentPlay?.durationinSecs ?: 0f

    override val currentPlayTime: Float
        get() {
            val current = currentPlay ?: return targetPosition ?: 0f
            val relative = (mCachedPositionMs - current.startTimeMs) / 1000f
            // Until the device's reported position catches up to where we just
            // seeked, show the target to avoid backwards jumps in the UI.
            targetPosition?.let { if (relative < it - 1.5f) return it }
            return relative.coerceIn(0f, current.durationinSecs)
        }

    // ── MixingAudioPlayer: track list ────────────────────────────────────────

    override fun addAudioAsset(play: AudioFile) {
        cmdHandler.post { mTrackList.add(play) }
    }

    override fun addAudioAssets(play: List<AudioFile>) {
        cmdHandler.post { mTrackList.addAll(play) }
    }

    /** Entry point used by [AudioBookPlayer.switchToSonosPlayer]. */
    fun setMediaItems(play: List<AudioFile>, startIndex: Int, positionMs: Long) {
        cmdHandler.post {
            mTrackList.clear()
            mTrackList.addAll(play)
            currentIndex = startIndex.coerceIn(0, (play.size - 1).coerceAtLeast(0))
            pendingPositionSec = positionMs / 1000f
            targetPosition = pendingPositionSec
            loadedIndex = -1
            loadedPath = null
        }
    }

    // ── MixingAudioPlayer: transport ─────────────────────────────────────────

    override fun seekToFile(fileIndex: Int) {
        cmdHandler.post {
            if (fileIndex !in mTrackList.indices) return@post
            currentIndex = fileIndex
            pendingPositionSec = 0f
            targetPosition = 0f
            if (state == State.PLAYING) loadChapter(fileIndex, 0f, autoPlay = true)
        }
    }

    override fun seekTo(seconds: Float) {
        cmdHandler.post {
            pendingPositionSec = seconds
            targetPosition = seconds
            val current = currentPlay ?: return@post
            if (usesHls(current)) {
                // The next play must load a playlist anchored at this offset even
                // when the user seeks while paused.
                loadedIndex = -1
                loadedPath = null
                if (state == State.PLAYING) loadChapter(currentIndex, seconds, autoPlay = true)
                return@post
            }
            if (state == State.PLAYING && loadedIndex == currentIndex) {
                val absolute = current.startTimeMs / 1000f + seconds
                safeCall { transportDevice.seek(SonosTime.format(absolute)) }
            }
        }
    }

    override fun play() {
        cmdHandler.post {
            transportCommandGeneration++ // cancel a delayed pause from TRANSITIONING
            val file = currentPlay ?: return@post
            ensureTransportCoordinator()
            Log.d(
                TAG,
                "Play requested: chapter=$currentIndex loaded=$loadedIndex " +
                    "state=$state position=${"%.2f".format(currentPlayTime)}s hls=${usesHls(file)}"
            )
            if (loadedIndex == currentIndex && loadedPath == file.path) {
                // Resume an already-loaded chapter. A quick pause/resume works with a
                // plain play(), but after a long pause Sonos may have dropped the
                // stream URI (or our LAN media server was torn down with the paused
                // service), so play() silently no-ops. Optimistically resume, then
                // have the poller verify it actually started — reloading if not.
                val resumePos = currentPlayTime
                if (safeCall { transportDevice.play() }) updateState(State.PLAYING)
                awaitingResume = true
                resumeTargetSec = resumePos
                resumeGracePolls = 0
            } else {
                loadChapter(currentIndex, pendingPositionSec, autoPlay = true)
            }
            startPoller()
        }
    }

    override fun pause() {
        cmdHandler.post {
            awaitingResume = false
            reloadAttempts = 0
            val generation = ++transportCommandGeneration
            ensureTransportCoordinator()
            Log.d(TAG, "Pause requested: state=$state generation=$generation")
            // Reflect the user's intent immediately. Sonos rejects Pause with
            // UPnP 701 while SetAVTransportURI is still TRANSITIONING, so the
            // command itself is issued once the speaker reaches PLAYING.
            updateState(State.PAUSED)
            stopPoller()
            pauseRemoteWhenReady(generation, 0)
        }
    }

    override fun skip() {
        cmdHandler.post {
            val next = currentIndex + 1
            if (next in mTrackList.indices) {
                pendingPositionSec = 0f
                loadChapter(next, 0f, autoPlay = state == State.PLAYING)
            }
        }
    }

    override fun flush() {
        cmdHandler.post {
            mTrackList.clear()
            currentIndex = 0
            loadedIndex = -1
            loadedPath = null
            targetPosition = 0f
            stopPoller()
        }
    }

    override fun flushAndIncludeCurrent(bTrue: Boolean) = flush()

    override fun destroy() {
        cmdHandler.post {
            transportCommandGeneration++
            stopPoller()
            safeCall { transportDevice.stop() }
            transportThread.quitSafely()
        }
    }

    // ── Loading & polling ────────────────────────────────────────────────────

    /**
     * Make [index] the active chapter on the device. Reuses the current stream
     * with an in-file `seek` when the next chapter shares the same physical file
     * (M4B), otherwise issues a fresh `playUri`.
     */
    private fun loadChapter(index: Int, relativeSec: Float, autoPlay: Boolean) {
        val file = mTrackList.getOrNull(index) ?: return
        ensureTransportCoordinator()
        val absolute = file.startTimeMs / 1000f + relativeSec
        hlsTimelineOriginRelativeSec = if (usesHls(file)) relativeSec else 0f
        currentIndex = index
        targetPosition = relativeSec
        isPlayingReported = false
        awaitingResume = false
        lastProgressRelative = relativeSec

        // M4B playback uses a short HLS timeline anchored at this chapter offset,
        // so it must reload on each chapter jump rather than seek in the original
        // file's absolute timeline.
        val sameFile = !usesHls(file) && loadedPath == file.path && loadedIndex >= 0
        Log.d(
            TAG,
            "Loading chapter: index=$index name='${file.name}' relative=${"%.2f".format(relativeSec)}s " +
                "autoPlay=$autoPlay hls=${usesHls(file)} sameFile=$sameFile"
        )
        if (autoPlay) transportCommandGeneration++
        val ok = if (sameFile) {
            // Same physical M4B already streaming — just jump within it.
            val seeked = safeCall { transportDevice.seek(SonosTime.format(absolute)) }
            if (autoPlay) safeCall { transportDevice.play() }
            seeked
        } else {
            val url = resolveFileUrl(file, relativeSec)
            if (url == null) {
                // Couldn't even build a URL (server unrecoverable) — give up casting
                // and hand playback back to the phone.
                Log.e(TAG, "No cast-server URL available for ${file.name} — falling back to local")
                stopPoller()
                callbackHandler.post {
                    mEventListener?.onPlayFailedToPrepare(file, IllegalStateException("Cast server unavailable"))
                    onConnectionLost?.invoke()
                }
                return
            }
            Log.d(TAG, "Sending playUri: ${url.substringBefore('?')}?<redacted>")
            val played = playUriWithCoordinatorRetry(url, file) // auto-plays
            if (played && absolute > 0f && !usesHls(file)) safeCall { transportDevice.seek(SonosTime.format(absolute)) }
            if (played && !autoPlay) {
                val generation = ++transportCommandGeneration
                pauseRemoteWhenReady(generation, 0)
            }
            played
        }

        if (ok) {
            loadedIndex = index
            loadedPath = file.path
            updateState(if (autoPlay) State.PLAYING else State.READY_TO_PLAY)
            Log.d(TAG, "Chapter handoff accepted: index=$index autoPlay=$autoPlay")
            callbackHandler.post { mEventListener?.onPlayItemReadyForPlayback(file) }
            if (autoPlay) {
                // Verify on the next polls that the stream really started.
                awaitingResume = true
                resumeTargetSec = relativeSec
                resumeGracePolls = 0
            }
        } else {
            val error = IllegalStateException(
                "Sonos rejected chapter handoff on ${transportDevice.ipAddress}"
            )
            Log.e(TAG, "Chapter handoff failed: index=$index name='${file.name}'")
            updateState(State.STALLED)
            stopPoller()
            callbackHandler.post {
                mEventListener?.onPlayFailedToPrepare(file, error)
                onConnectionLost?.invoke()
            }
        }
    }

    private fun startPoller() {
        if (poller != null) return
        val r = object : Runnable {
            override fun run() {
                pollOnce()
                if (poller != null) cmdHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
        poller = r
        cmdHandler.postDelayed(r, POLL_INTERVAL_MS)
    }

    private fun stopPoller() {
        poller?.let { cmdHandler.removeCallbacks(it) }
        poller = null
    }

    /**
     * Sonos reports UPnP 701 when Pause is sent during a URI transition (and on
     * some firmware when it is already paused/stopped). Querying the transport
     * state and retrying only TRANSITIONING/701 makes Pause idempotent while a
     * generation token prevents a stale retry from pausing a later Play command.
     */
    private fun pauseRemoteWhenReady(generation: Int, attempt: Int) {
        if (generation != transportCommandGeneration) return
        val remoteState = try {
            transportDevice.playState
        } catch (e: Exception) {
            Log.w(TAG, "Could not read Sonos state before pause", e)
            return
        }

        when (remoteState) {
            PlayState.PLAYING -> {
                Log.d(TAG, "Pausing Sonos after $attempt transition checks")
                try {
                    transportDevice.pause()
                } catch (e: UPnPSonosControllerException) {
                    if (e.errorCode == 701) schedulePauseRetry(generation, attempt)
                    else Log.w(TAG, "Sonos pause failed", e)
                } catch (e: Exception) {
                    Log.w(TAG, "Sonos pause failed", e)
                }
            }
            PlayState.TRANSITIONING -> {
                if (attempt == 0 || attempt % 5 == 0) {
                    Log.d(TAG, "Pause waiting for Sonos transition (attempt=$attempt)")
                }
                schedulePauseRetry(generation, attempt)
            }
            PlayState.PAUSED_PLAYBACK, PlayState.STOPPED, PlayState.ERROR ->
                Log.d(TAG, "Pause already satisfied by remote state=$remoteState")
        }
    }

    private fun schedulePauseRetry(generation: Int, attempt: Int) {
        if (attempt >= PAUSE_RETRY_ATTEMPTS) {
            Log.w(TAG, "Sonos did not leave TRANSITIONING before pause timeout")
            return
        }
        cmdHandler.postDelayed(
            { pauseRemoteWhenReady(generation, attempt + 1) },
            PAUSE_RETRY_DELAY_MS
        )
    }

    private fun pollOnce() {
        val current = currentPlay ?: return
        val playState: PlayState
        val positionSec: Float
        try {
            playState = transportDevice.playState
            positionSec = SonosTime.parseToSeconds(transportDevice.currentTrackInfo.position)
            consecutiveErrors = 0
        } catch (e: Exception) {
            onPollError(e)
            return
        }

        if (playState != lastLoggedRemoteState) {
            Log.d(
                TAG,
                "Remote state: ${lastLoggedRemoteState ?: "UNKNOWN"} → $playState " +
                    "position=${"%.2f".format(positionSec)}s chapter=$currentIndex " +
                    "awaitingStart=$awaitingResume reloads=$reloadAttempts"
            )
            lastLoggedRemoteState = playState
        }

        mCachedPositionMs = (
            (positionSec + if (usesHls(current)) {
                current.startTimeMs / 1000f + hlsTimelineOriginRelativeSec
            } else 0f) * 1000
        ).toLong()
        val relative = if (usesHls(current)) {
            positionSec + hlsTimelineOriginRelativeSec
        } else {
            positionSec - current.startTimeMs / 1000f
        }
        val chapterDuration = current.durationinSecs

        // ── Resume / load verification ───────────────────────────────────────
        // After issuing play()/playUri we expect the device to be PLAYING shortly.
        // If it isn't within a short grace window, the stream URI was dropped (long
        // pause) or our LAN server was gone — reconnect and reload at the saved
        // position instead of leaving the UI "playing" over silence.
        if (awaitingResume) {
            if (playState == PlayState.PLAYING) {
                awaitingResume = false
                reloadAttempts = 0
            } else {
                resumeGracePolls++
                // A clear failure (STOPPED/PAUSED/ERROR) is acted on quickly; genuine
                // buffering (TRANSITIONING) is given a longer leash before reloading.
                val failedFast = playState != PlayState.TRANSITIONING &&
                    resumeGracePolls >= RESUME_GRACE_POLLS
                val stuck = resumeGracePolls >= RESUME_GRACE_POLLS * 3
                if (failedFast || stuck) {
                    awaitingResume = false
                    Log.d(TAG, "Playback did not start (state=$playState) — reloading at $resumeTargetSec")
                    reloadCurrent(resumeTargetSec)
                } else {
                    callbackHandler.post {
                        mEventListener?.onProgressUpdate(
                            current, resumeTargetSec.coerceIn(0f, chapterDuration), chapterDuration
                        )
                    }
                }
                return
            }
        }

        // Reflect device transport state.
        when (playState) {
            PlayState.PLAYING -> {
                updateState(State.PLAYING)
                if (!isPlayingReported) {
                    isPlayingReported = true
                    callbackHandler.post { mEventListener?.onPlayItemBeganPlayback(current) }
                }
            }
            PlayState.TRANSITIONING -> updateState(State.STALLED)
            PlayState.PAUSED_PLAYBACK -> updateState(State.PAUSED)
            else -> { /* STOPPED / ERROR handled below */ }
        }

        // Don't run end-of-chapter logic until the device has caught up to the
        // position we last seeked to (prevents a stale reading double-advancing).
        val caughtUp = targetPosition?.let { relative >= it - 1.5f } ?: true
        if (caughtUp) targetPosition = null
        if (playState == PlayState.PLAYING) lastProgressRelative = relative

        if (caughtUp && isPlayingReported) {
            if (relative >= chapterDuration - CHAPTER_END_EPSILON) {
                callbackHandler.post { mEventListener?.onProgressUpdate(current, chapterDuration, chapterDuration) }
                advanceChapter(current)
                return
            }
            if (playState == PlayState.STOPPED) {
                if (usesHls(current)) {
                    // The finite VOD playlist has no next receiver item. Sonos
                    // commonly resets RelTime to zero at EOF, so position cannot
                    // distinguish this from a dropped stream after STOPPED. A
                    // user pause stops this poller before issuing Pause, and a
                    // load failure is handled by awaitingResume above; reaching
                    // STOPPED here after genuine PLAYING is therefore natural EOF.
                    Log.d(
                        TAG,
                        "HLS transport stopped after playback — treating as chapter EOF " +
                            "(lastProgress=$lastProgressRelative/$chapterDuration)"
                    )
                    callbackHandler.post {
                        mEventListener?.onProgressUpdate(current, chapterDuration, chapterDuration)
                    }
                    advanceChapter(current)
                } else if (lastProgressRelative >= chapterDuration - STOPPED_END_TOLERANCE) {
                    // STOP near the end ⇒ a single-file (multi-file book) chapter
                    // finished naturally.
                    callbackHandler.post { mEventListener?.onProgressUpdate(current, chapterDuration, chapterDuration) }
                    advanceChapter(current)
                } else {
                    // STOP far from the end ⇒ the stream died mid-chapter (URI
                    // dropped / server gone) — reconnect and reload here.
                    Log.d(TAG, "Stream stopped mid-chapter at $lastProgressRelative/$chapterDuration — reloading")
                    reloadCurrent(lastProgressRelative)
                }
                return
            }
        }

        callbackHandler.post {
            mEventListener?.onProgressUpdate(current, currentPlayTime, chapterDuration)
        }
    }

    /**
     * Reconnect to the speaker by re-streaming the current chapter from
     * [relativeSec]. Used when a resume or in-progress stream silently failed
     * (Sonos dropped the URI, or the LAN media server was torn down). After
     * [MAX_RELOAD_ATTEMPTS] unsuccessful tries, falls back to local playback.
     */
    private fun reloadCurrent(relativeSec: Float) {
        if (reloadAttempts >= MAX_RELOAD_ATTEMPTS) {
            Log.w(TAG, "Reload attempts exhausted — falling back to local playback")
            reloadAttempts = 0
            stopPoller()
            callbackHandler.post { onConnectionLost?.invoke() }
            return
        }
        reloadAttempts++
        ensureServerRunning()
        // Force a fresh playUri (not a cheap in-file seek).
        loadedIndex = -1
        loadedPath = null
        pendingPositionSec = relativeSec
        loadChapter(currentIndex, relativeSec, autoPlay = true)
    }

    /** Make sure the embedded LAN media server is up (it may have been torn down
     *  with the foreground service during a long pause) before re-streaming. */
    private fun ensureServerRunning() {
        if (PlayerInstance.mediaCastServer == null) {
            PlayerInstance.startService()
        }
    }

    private fun advanceChapter(finished: AudioFile) {
        callbackHandler.post {
            mEventListener?.onPlayItemFinishedPlayback(
                finished,
                MixingAudioPlayer.PLAY_COMPLETION_REACHED_END,
                null,
            )
        }
        val next = currentIndex + 1
        if (next in mTrackList.indices) {
            Log.d(TAG, "Chapter '${finished.name}' ended — advancing to index $next")
            pendingPositionSec = 0f
            loadChapter(next, 0f, autoPlay = true)
        } else {
            Log.d(TAG, "Last chapter '${finished.name}' ended — completed")
            updateState(State.COMPLETED)
            stopPoller()
        }
    }

    private fun onPollError(e: Exception) {
        consecutiveErrors++
        Log.w(TAG, "Sonos poll failed ($consecutiveErrors/$MAX_CONSECUTIVE_ERRORS)", e)
        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            stopPoller()
            callbackHandler.post { onConnectionLost?.invoke() }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun ensureTransportCoordinator(force: Boolean = false): SonosDevice {
        if (transportCoordinatorResolved && !force) return transportDevice
        transportDevice = try {
            device.coordinator.also { coordinator ->
                Log.d(
                    TAG,
                    "Transport routing: selected=${device.ipAddress} coordinator=${coordinator.ipAddress}"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve Sonos group coordinator; using selected speaker", e)
            device
        }
        transportCoordinatorResolved = true
        return transportDevice
    }

    private fun playUriWithCoordinatorRetry(url: String, file: AudioFile): Boolean {
        val metadata = buildMetadata(file)
        return try {
            transportDevice.playUri(url, metadata)
            true
        } catch (e: UPnPSonosControllerException) {
            if (e.errorCode != 1023) {
                Log.w(TAG, "Sonos playUri failed with UPnP ${e.errorCode}", e)
                false
            } else {
                Log.w(
                    TAG,
                    "AVTransport is locked (UPnP 1023); refreshing the coordinator before takeover"
                )
                val previousIp = transportDevice.ipAddress
                val coordinator = ensureTransportCoordinator(force = true)
                if (coordinator.ipAddress != previousIp) {
                    try {
                        coordinator.playUri(url, metadata)
                        Log.d(TAG, "playUri accepted by coordinator ${coordinator.ipAddress}")
                        true
                    } catch (retryError: UPnPSonosControllerException) {
                        if (retryError.errorCode != 1023) {
                            Log.w(TAG, "Sonos coordinator playUri retry failed", retryError)
                            false
                        } else {
                            Log.w(TAG, "Coordinator ${coordinator.ipAddress} is also transport-locked")
                            takeOverLockedTransportAndPlay(url, metadata)
                        }
                    } catch (retryError: Exception) {
                        Log.w(TAG, "Sonos coordinator playUri retry failed", retryError)
                        false
                    }
                } else {
                    takeOverLockedTransportAndPlay(url, metadata)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Sonos playUri failed", e)
            false
        }
    }

    /**
     * Replace a coordinator source which has made AVTransport read-only. This is
     * deliberately only reached after SetAVTransportURI returned 1023; normal
     * paused audiobook playback is never stopped just to reload a chapter.
     */
    private fun takeOverLockedTransportAndPlay(url: String, metadata: TrackMetadata): Boolean {
        var remoteState = try {
            transportDevice.playState
        } catch (stateError: Exception) {
            Log.w(TAG, "Could not read locked Sonos transport state", stateError)
            null
        }
        val remoteUri = try {
            transportDevice.currentTrackInfo.uri
        } catch (trackError: Exception) {
            Log.w(TAG, "Could not read locked Sonos source URI", trackError)
            null
        }
        Log.w(
            TAG,
            "Taking over locked transport: device=${transportDevice.ipAddress} " +
                "state=${remoteState ?: "UNKNOWN"} source=${redactUri(remoteUri)}"
        )

        var reachedStopped = remoteState == PlayState.STOPPED
        var stopAccepted = reachedStopped
        if (!reachedStopped) {
            try {
                transportDevice.stop()
                stopAccepted = true
                Log.d(TAG, "Stop accepted for locked transport; waiting for STOPPED")
            } catch (stopError: UPnPSonosControllerException) {
                // TRANSITIONING commonly returns 701. Keep polling; if it settles
                // into PLAYING/PAUSED we issue one more Stop below.
                Log.w(
                    TAG,
                    "Initial takeover Stop returned UPnP ${stopError.errorCode}; waiting for a stable state"
                )
            } catch (stopError: Exception) {
                Log.w(TAG, "Initial takeover Stop failed", stopError)
            }

            var retriedStop = stopAccepted
            for (attempt in 0 until TAKEOVER_STOP_ATTEMPTS) {
                try {
                    Thread.sleep(TAKEOVER_STOP_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                remoteState = try {
                    transportDevice.playState
                } catch (stateError: Exception) {
                    Log.w(TAG, "Takeover state check ${attempt + 1} failed", stateError)
                    null
                }
                if (remoteState == PlayState.STOPPED) {
                    reachedStopped = true
                    break
                }
                if (!retriedStop && remoteState != null && remoteState != PlayState.TRANSITIONING) {
                    retriedStop = true
                    try {
                        transportDevice.stop()
                        stopAccepted = true
                        Log.d(TAG, "Takeover Stop accepted after state settled to $remoteState")
                    } catch (stopError: Exception) {
                        Log.w(TAG, "Takeover Stop retry failed in state $remoteState", stopError)
                    }
                }
            }
        }

        if (!reachedStopped) {
            Log.w(
                TAG,
                "Transport did not report STOPPED after takeover wait " +
                    "(state=${remoteState ?: "UNKNOWN"}, stopAccepted=$stopAccepted); trying URI replacement once"
            )
        } else {
            Log.d(TAG, "Transport takeover ready: state=STOPPED")
        }

        // First preserve rich Now Playing information. Some sources keep their
        // metadata fields read-only even after Stop; an empty DIDL payload is a
        // valid SetAVTransportURI request and is the most compatible fallback.
        try {
            transportDevice.playUri(url, metadata)
            Log.d(TAG, "playUri accepted after transport takeover")
            return true
        } catch (retryError: UPnPSonosControllerException) {
            if (retryError.errorCode != 1023) {
                Log.w(TAG, "playUri after transport takeover failed", retryError)
                return false
            }
            Log.w(TAG, "Transport still rejects metadata; retrying SetAVTransportURI without DIDL metadata")
        } catch (retryError: Exception) {
            Log.w(TAG, "playUri after transport takeover failed", retryError)
            return false
        }

        return try {
            transportDevice.playUri(url, null)
            Log.d(TAG, "Metadata-free playUri accepted after transport takeover")
            true
        } catch (finalError: Exception) {
            Log.e(
                TAG,
                "Sonos refused metadata-free playUri after takeover: " +
                    "device=${transportDevice.ipAddress} state=${remoteState ?: "UNKNOWN"}",
                finalError
            )
            false
        }
    }

    private fun redactUri(uri: String?): String {
        if (uri.isNullOrBlank()) return "<none>"
        val queryIndex = uri.indexOf('?')
        val redacted = if (queryIndex >= 0) uri.substring(0, queryIndex) + "?<redacted>" else uri
        return if (redacted.length > 180) redacted.take(180) + "…" else redacted
    }

    private fun updateState(newState: State) {
        if (newState == state) return
        state = newState
        callbackHandler.post { mEventListener?.onPlayerStateChanged(newState) }
    }

    private fun buildMetadata(file: AudioFile): TrackMetadata {
        val artUrl = PlayerInstance.mediaCastServer?.getArtUrl(file.audioBookId) ?: ""
        return TrackMetadata(
            file.name,
            file.artist ?: "",
            file.artist ?: "",
            file.album ?: "",
            artUrl
        )
    }

    /** The cast server may still be binding its socket; retry briefly. Runs on
     *  the player looper thread, so a short blocking wait here is acceptable. */
    private fun resolveFileUrl(file: AudioFile, relativeSec: Float): String? {
        repeat(URL_RETRY_ATTEMPTS) { attempt ->
            val url = PlayerInstance.mediaCastServer?.let { server ->
                if (usesHls(file)) {
                    val start = file.startTimeMs + (relativeSec * 1000).toLong()
                    val remaining = (file.durationinSecs * 1000).toLong() - (relativeSec * 1000).toLong()
                    server.getHlsUrl(file.path, start, remaining)
                } else server.getFileUrl(file.path, file.index)
            }
            if (!url.isNullOrEmpty()) {
                if (attempt > 0) Log.d(TAG, "Media server URL ready after ${attempt + 1} attempts")
                return url
            }
            Log.d(TAG, "Waiting for media server URL (attempt=${attempt + 1}/$URL_RETRY_ATTEMPTS)")
            // Server missing or not yet bound (e.g. torn down during a long pause) —
            // (re)start the playback service, which recreates and starts it.
            if (attempt == 0) PlayerInstance.startService()
            try { Thread.sleep(URL_RETRY_DELAY_MS) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    private fun usesHls(file: AudioFile): Boolean = file.path.substringBefore('?').endsWith(".m4b", true)

    /** Run a blocking Sonos SOAP call, swallowing errors. Returns true on success. */
    private inline fun safeCall(block: () -> Unit): Boolean {
        return try {
            block()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Sonos command failed", e)
            false
        }
    }
}
