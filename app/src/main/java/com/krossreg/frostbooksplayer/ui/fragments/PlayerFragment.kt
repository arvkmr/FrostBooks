package com.krossreg.frostbooksplayer.ui.fragments

import android.app.AlertDialog
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.edit
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.material.slider.Slider
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.core.objects.AudioBook
import com.krossreg.frostbooksplayer.core.AudioBookPlayer
import com.krossreg.frostbooksplayer.core.objects.AudioFile
import com.krossreg.frostbooksplayer.core.objects.Bookmark
import com.krossreg.frostbooksplayer.core.CoverApi
import com.krossreg.frostbooksplayer.core.objects.PlayListener
import com.krossreg.frostbooksplayer.core.objects.State
import com.krossreg.frostbooksplayer.core.objects.StateListener
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.db.MediaOrigin
import com.krossreg.frostbooksplayer.audiobookshelf.playback.AudiobookshelfPlaybackCoordinator
import com.krossreg.frostbooksplayer.core.listenread.ListenReadCoordinator
import com.krossreg.frostbooksplayer.core.listenread.ListenReadRepository
import com.krossreg.frostbooksplayer.core.sonos.SonosDiscoveryManager
import com.krossreg.frostbooksplayer.ui.viewmodels.BookmarksViewModel
import com.krossreg.frostbooksplayer.ui.adapters.CastDeviceAdapter
import com.krossreg.frostbooksplayer.ui.adapters.CastTarget
import com.krossreg.frostbooksplayer.ui.adapters.AudioRecyclerAdapter
import com.krossreg.frostbooksplayer.ui.viewmodels.toAudioBook
import com.krossreg.frostbooksplayer.ui.playback.PlaybackButtonAnimator
import com.krossreg.frostbooksplayer.utils.ImageUtils
import com.krossreg.frostbooksplayer.utils.SquareCoverArt
import com.krossreg.frostbooksplayer.utils.DeviceUtils
import com.krossreg.frostbooksplayer.premium.PremiumEntitlementManager
import com.krossreg.frostbooksplayer.audiobookshelf.db.AudiobookshelfDao
import com.krossreg.frostbooksplayer.audiobookshelf.download.AudiobookshelfDownloadCoordinator
import com.krossreg.frostbooksplayer.core.db.EbookDao
import com.krossreg.frostbooksplayer.ui.openOrDownloadAudiobookshelfEbook
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import java.util.Locale

/**
 * A simple [androidx.fragment.app.Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
@AndroidEntryPoint
class PlayerFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: AudioBookPlayer
    private val viewModel: BookmarksViewModel by viewModels()

    // Keep Google Cast discovery active while the player is visible. The Cast
    // framework only converts a route selection into a SessionManager session
    // while discovery is running; without a persistent callback (we previously
    // only scanned while the device dialog was open, and tore it down on tap)
    // selectRoute() succeeds but onSessionStarted never fires.
    private val castDiscoverySelector: MediaRouteSelector by lazy {
        MediaRouteSelector.Builder()
            .addControlCategory(
                CastMediaControlIntent.categoryForCast(
                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
                )
            )
            .build()
    }
    private val castDiscoveryCallback = object : MediaRouter.Callback() {}
    @Inject lateinit var repository: AudioRepository
    @Inject lateinit var audiobookshelfPlayback: AudiobookshelfPlaybackCoordinator
    @Inject lateinit var listenReadRepository: ListenReadRepository
    @Inject lateinit var listenReadCoordinator: ListenReadCoordinator
    @Inject lateinit var audiobookshelfDao: AudiobookshelfDao
    @Inject lateinit var audiobookshelfDownloads: AudiobookshelfDownloadCoordinator
    @Inject lateinit var ebookDao: EbookDao
    private var isSeeking = false
    private var isPositionLocked = true
    private var listenReadLinkJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val start = System.currentTimeMillis()
        Log.d("PERF", "PlayerFragment.onCreate starting")
        super.onCreate(savedInstanceState)
        isPositionLocked = savedInstanceState?.getBoolean(STATE_POSITION_LOCKED, true) ?: true
        player = PlayerInstance.getInstance()
        Log.d("PERF", "PlayerFragment.onCreate finished in ${System.currentTimeMillis() - start}ms")
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val start = System.currentTimeMillis()
        Log.d("PERF", "PlayerFragment.onCreateView starting")
        val view = inflater.inflate(R.layout.player_fragment, container, false)
        Log.d("PERF", "PlayerFragment.onCreateView finished in ${System.currentTimeMillis() - start}ms")
        return view
    }

    private lateinit var stopBtn: ImageButton
    private lateinit var playButtonAnimator: PlaybackButtonAnimator
    private lateinit var progressBar: SeekBar
    private lateinit var progressLockButton: ImageButton
    private lateinit var trackStart: TextView
    private lateinit var trackEnd: TextView
    private lateinit var chapterProgressBar: SeekBar
    private lateinit var chapterStart: TextView
    private lateinit var chapterEnd: TextView
    private lateinit var chapterTitle: TextView
    private lateinit var bookTitle: TextView
    private lateinit var author: TextView
    private lateinit var coverImg: ImageView
    private var coverLoadGeneration = 0L
    private lateinit var skipBackwardBtn: ImageButton
    private lateinit var skipForwardBtn: ImageButton
    private lateinit var skipBackwardValue: TextView
    private lateinit var skipForwardValue: TextView
    private lateinit var sleepBtn: ImageButton
    private lateinit var sleepCountdown: TextView
    private lateinit var castBtn: ImageButton

    private val skipResetHandler = Handler(Looper.getMainLooper())
    private val skipBackwardSequence = SkipTapSequence()
    private val skipForwardSequence = SkipTapSequence()
    private val resetSkipBackwardRunnable = Runnable {
        skipBackwardSequence.reset()
        resetSkipButtonAppearance(skipBackwardBtn, skipBackwardValue, "skip_backward", 15)
    }
    private val resetSkipForwardRunnable = Runnable {
        skipForwardSequence.reset()
        resetSkipButtonAppearance(skipForwardBtn, skipForwardValue, "skip_forward", 30)
    }

    private val sleepUpdateHandler = Handler(Looper.getMainLooper())
    private val sleepUpdateRunnable = object : Runnable {
        override fun run() {
            updateSleepTimerButton()
            updateCastButton()
            updatePlaybackSpeedButton()
            sleepUpdateHandler.postDelayed(this, 1000L)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val startOverall = System.currentTimeMillis()
        Log.d("PERF", "PlayerFragment.onViewCreated starting")
        super.onViewCreated(view, savedInstanceState)

        // ... find views ...
        stopBtn = view.findViewById(R.id.stopBtn)
        playButtonAnimator = PlaybackButtonAnimator(
            button = stopBtn,
            playDrawable = R.drawable.ic_btn_play,
            pauseDrawable = R.drawable.ic_btn_stop,
            loadingBackgroundColor = R.color.color_accent,
            loadingForegroundColor = android.R.color.white,
            loadingSizeDp = 56,
        )
        progressBar = view.findViewById(R.id.progressBar)
        progressLockButton = view.findViewById(R.id.progressLockButton)
        trackStart = view.findViewById(R.id.trackStart)
        trackEnd = view.findViewById(R.id.trackEnd)
        chapterProgressBar = view.findViewById(R.id.chapterProgressBar)
        chapterStart = view.findViewById(R.id.chapterStart)
        chapterEnd = view.findViewById(R.id.chapterEnd)
        chapterTitle = view.findViewById(R.id.chapterTitle)
        bookTitle = view.findViewById(R.id.bookTitle)
        author = view.findViewById(R.id.author)
        coverImg = view.findViewById(R.id.coverImg)

        updateMainProgressBarInteractivity(player.state == State.STALLED)

        val backBtn = view.findViewById<ImageButton>(R.id.backBtn)
        val forwardBtn = view.findViewById<ImageButton>(R.id.forwardBtn)
        skipBackwardBtn = view.findViewById(R.id.leftRotate)
        skipForwardBtn = view.findViewById(R.id.rightRotate)
        skipBackwardValue = view.findViewById(R.id.skipBackwardValue)
        skipForwardValue = view.findViewById(R.id.skipForwardValue)
        val bookmarkBtn = view.findViewById<ImageButton>(R.id.bookmark)
        val speedBtn = view.findViewById<Button>(R.id.speedButton)
        sleepBtn = view.findViewById(R.id.sleepTimerButton)
        sleepCountdown = view.findViewById(R.id.sleepTimerCountdown)
        castBtn = view.findViewById(R.id.castButton)
        val chaptersBtn = view.findViewById<ImageButton>(R.id.chaptersBtn)
        val listenReadBtn = view.findViewById<ImageButton>(R.id.listenReadButton)
        // Listen & Read needs the Soniqo speech engine, which only ships 64-bit native
        // libraries. On a 32-bit device the feature can never run, so don't advertise it --
        // offering the button and refusing after the tap is a worse experience than not
        // showing it. ConstraintLayout re-spreads the button row around the GONE view.
        listenReadBtn.visibility = if (listenReadCoordinator.isSupported) View.VISIBLE else View.GONE
        if (DeviceUtils.isEinkDevice()) listenReadBtn.setImageResource(R.drawable.ic_listen_read_eink)
        val downBtn = view.findViewById<ImageButton>(R.id.down)


        // Handle bookId argument properly
        val argBookId = arguments?.getLong("bookId", -1L) ?: -1L
        Log.d("PERF", "argBookId: $argBookId")
        if (argBookId != -1L) {
            if (player.activeBook?.audioBookId != argBookId) {
                lifecycleScope.launch {
                    val startBookLoad = System.currentTimeMillis()
                    val bookAndFiles = withContext(Dispatchers.IO) {
                        repository.getAudioBookById(argBookId)
                    }
                    Log.d("PERF", "DB book sync load took ${System.currentTimeMillis() - startBookLoad}ms")
                    if (bookAndFiles != null) {
                        val book = bookAndFiles.toAudioBook()
                        if (book.origin == MediaOrigin.AUDIOBOOKSHELF) {
                            // Defense in depth: the coordinator reports streaming failures
                            // via `false`, but any residual exception (DB, parsing) must not
                            // kill the coroutine that outlives this screen.
                            val restored = runCatching { audiobookshelfPlayback.restore(book) }
                                .getOrDefault(false)
                            if (!restored) {
                                // The progress refresh may succeed even if preparing audio
                                // fails. Keep that checkpoint when displaying the book.
                                val refreshedBook = withContext(Dispatchers.IO) {
                                    repository.getAudioBookById(book.audioBookId)?.toAudioBook()
                                } ?: book
                                player.restoreActiveBook(refreshedBook)
                            }
                        } else {
                            player.activeBook = book
                            val lastFileIndex = book.currentIndex
                            if (lastFileIndex in book.audioFileList.indices) {
                                val lastFile = book.audioFileList[lastFileIndex]
                                player.resumeRestored(lastFile, lastFile.elapsedSeconds)
                            } else if (book.audioFileList.isNotEmpty()) {
                                player.resumeRestored(book.audioFileList[0], 0f)
                            }
                        }
                        updateUI(player.activeBook ?: book, player.state)
                    }
                }
            }
        }

        // Setup button click listeners
        stopBtn.setOnClickListener {
            if (player.state == State.PLAYING) {
                player.pause()
            } else if (player.activeBook != null) {
                playButtonAnimator.renderLoadingRequest()
                val active = player.activeBook ?: return@setOnClickListener
                if (active.origin == MediaOrigin.AUDIOBOOKSHELF) {
                    lifecycleScope.launch {
                        if (!runCatching { audiobookshelfPlayback.play(active) }.getOrDefault(false)) {
                            playButtonAnimator.render(player.state)
                            Toast.makeText(
                                requireContext(),
                                R.string.msg_audiobookshelf_playback_is_unavailable_on_this_network,
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                } else {
                    player.play()
                }
            }
        }

        progressLockButton.setOnClickListener {
            isPositionLocked = !isPositionLocked
            updateMainProgressBarInteractivity(player.state == State.STALLED)
        }

        progressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    trackStart.text = formatTime(progress.toFloat())
                    trackEnd.text = "-" + formatTime(progressBar.max.toFloat() - progress)
                    updateChapterUIFromTotal(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                seekBar?.let {
                    player.seek(it.progress.toFloat())
                }
            }
        })

        chapterProgressBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    chapterStart.text = formatTime(progress.toFloat())
                    chapterEnd.text = "-" + formatTime(chapterProgressBar.max.toFloat() - progress)
                    updateTotalUIFromChapter(progress)
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                seekBar?.let {
                    player.getCurrentPlayer().seekTo(it.progress.toFloat())
                }
            }
        })

        backBtn.setOnClickListener {
            player.previous()
        }

        forwardBtn.setOnClickListener {
            player.skip()
        }

        skipBackwardBtn.setOnClickListener {
            val configuredSeconds = getConfiguredSkipSeconds("skip_backward", 15)
            val skipSeconds = skipBackwardSequence.next(
                configuredSeconds,
                SystemClock.elapsedRealtime()
            )
            skipBackwardValue.text = formatSkipDuration(skipSeconds)
            setSkipButtonTriggered(skipBackwardBtn, skipBackwardValue)
            player.seekCurrentBookBy(-skipSeconds.toFloat())
            skipResetHandler.removeCallbacks(resetSkipBackwardRunnable)
            skipResetHandler.postDelayed(resetSkipBackwardRunnable, SKIP_REPEAT_WINDOW_MILLIS)
        }

        skipForwardBtn.setOnClickListener {
            val configuredSeconds = getConfiguredSkipSeconds("skip_forward", 30)
            val skipSeconds = skipForwardSequence.next(
                configuredSeconds,
                SystemClock.elapsedRealtime()
            )
            skipForwardValue.text = formatSkipDuration(skipSeconds)
            setSkipButtonTriggered(skipForwardBtn, skipForwardValue)
            player.seekCurrentBookBy(skipSeconds.toFloat())
            skipResetHandler.removeCallbacks(resetSkipForwardRunnable)
            skipResetHandler.postDelayed(resetSkipForwardRunnable, SKIP_REPEAT_WINDOW_MILLIS)
        }

        val dotsBtn = view.findViewById<ImageButton>(R.id.dots)
        dotsBtn.setOnClickListener {
            showExtraOptions()
        }

        bookmarkBtn.setOnClickListener {
            showBookmarkOptions()
        }

        speedBtn.setOnClickListener {
            showSpeedDialog()
        }

        sleepBtn.setOnClickListener {
            showSleepTimerDialog()
        }

        // Initialize the Cast framework + session listener up front (on the main
        // thread — getSharedInstance() throws off-main) so a session can actually
        // be caught when the user picks a device.
        player.ensureCastInitialized()

        castBtn.setOnClickListener { showCastDeviceDialog() }

        chaptersBtn.setOnClickListener {
            val navHostFragment = requireActivity().supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
            navHostFragment?.navController?.navigate(R.id.navigation_tracks)
        }

        listenReadBtn.setOnClickListener { openListenRead(forceSelection = false) }

        downBtn.setOnClickListener { dismissWithAnimation() }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dismissWithAnimation()
            }
        })
        Log.d("PERF", "PlayerFragment.onViewCreated overall took ${System.currentTimeMillis() - startOverall}ms")
    }

    override fun onResume() {
        val start = System.currentTimeMillis()
        Log.d("PERF", "PlayerFragment.onResume starting")
        super.onResume()
        // Re-register here (not in onCreate): when navigating away and back the
        // fragment's view is recreated but onCreate doesn't re-run, so listeners
        // added in onCreate would be left removed and the page would stop updating.
        // addIfAbsent keeps these idempotent.
        player.addPlayListener(this)
        player.addStateListener(this)
        // Keep Cast discovery alive while visible so selecting a route actually
        // starts a Cast session (see castDiscoveryCallback).
        try {
            MediaRouter.getInstance(requireContext().applicationContext).addCallback(
                castDiscoverySelector,
                castDiscoveryCallback,
                MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY
            )
        } catch (e: Exception) {
            Log.w("CASTDBG", "Failed to start cast discovery", e)
        }
        // Refresh UI state on resume
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateUI(currentBook, player.state)
            updateListenReadButton(currentBook.audioBookId)
            val currentFile = player.getCurrentFile()
            if (currentFile != null) {
                val elapsedTime = player.getCurrentPosition()
                val duration = player.getCurrentDuration()
                val totalElapsed = player.currentPlaybackTime
                val totalDuration = player.currentPlayDuration
                onProgressUpdate(currentFile, currentBook, elapsedTime, duration, totalElapsed, totalDuration)
            }
            refreshActiveChapterLayout(currentBook.audioBookId)
        } else {
            // Handle case where player is opened without a book
            bookTitle.text = getString(R.string.no_book_selected)
            author.text = ""
            coverImg.setImageResource(R.drawable.book_default)
        }
        updateSkipButtonValues()
        updatePlaybackSpeedButton()
        // Keep the sleep-timer button's active state and countdown in sync.
        sleepUpdateHandler.removeCallbacks(sleepUpdateRunnable)
        sleepUpdateHandler.post(sleepUpdateRunnable)
        updateCastButton()
        Log.d("PERF", "PlayerFragment.onResume finished in ${System.currentTimeMillis() - start}ms")
    }

    /** Picks up chapter layouts changed by a settings-triggered background library scan. */
    private fun refreshActiveChapterLayout(audioBookId: Long) {
        viewLifecycleOwner.lifecycleScope.launch {
            val storedBook = withContext(Dispatchers.IO) {
                repository.getAudioBookById(audioBookId)
            }?.toAudioBook() ?: return@launch
            if (!player.refreshActiveBookIfChanged(storedBook)) return@launch

            val refreshedBook = player.getCurrentBook() ?: return@launch
            updateUI(refreshedBook, player.state)
            val currentFile = refreshedBook.audioFileList
                .getOrNull(refreshedBook.currentIndex) ?: return@launch
            val elapsedTime = currentFile.elapsedSeconds
            onProgressUpdate(
                file = currentFile,
                book = refreshedBook,
                elapsedTime = elapsedTime,
                duration = currentFile.durationinSecs,
                totalElapsedTime = player.calculateTotalElapsed(
                    refreshedBook,
                    currentFile,
                    elapsedTime,
                ),
                totalDuration = player.calculateTotalDuration(refreshedBook),
            )
        }
    }

    private fun updateUI(book: AudioBook?, state: State) {
        if (book == null || !::progressBar.isInitialized || !::chapterProgressBar.isInitialized) return

        bookTitle.text = book.name
        author.text = book.author

        playButtonAnimator.render(state)

        val isStalled = state == State.STALLED
        progressBar.isIndeterminate = isStalled
        chapterProgressBar.isIndeterminate = isStalled

        // The book position stays read-only until the user explicitly unlocks it.
        updateMainProgressBarInteractivity(isStalled)
        chapterProgressBar.isEnabled = !isStalled

        // Adjust thumb alpha to hide it during indeterminate state
        if (isStalled) {
            chapterProgressBar.thumb?.mutate()?.alpha = 0
        } else {
            chapterProgressBar.thumb?.mutate()?.alpha = 255
        }

        loadCover(book.albumArtURL)
    }

    /**
     * A locked book bar is displayed as progress only. Unlocking restores the thumb and
     * enables seeking; the chapter bar remains independently seekable in either state.
     */
    private fun updateMainProgressBarInteractivity(isStalled: Boolean) {
        val canSeekBook = !isPositionLocked && !isStalled
        progressBar.isEnabled = canSeekBook
        progressBar.thumb?.mutate()?.alpha = if (canSeekBook) 255 else 0
        progressLockButton.setImageResource(
            if (isPositionLocked) {
                R.drawable.ic_player_progress_locked
            } else {
                R.drawable.ic_player_progress_unlocked
            }
        )
        progressLockButton.contentDescription = getString(
            if (isPositionLocked) {
                R.string.unlock_playback_position
            } else {
                R.string.lock_playback_position
            }
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_POSITION_LOCKED, isPositionLocked)
        super.onSaveInstanceState(outState)
    }

    private fun loadCover(albumArtURL: String) {
        val loadGeneration = ++coverLoadGeneration
        if (albumArtURL.isEmpty()) {
            coverImg.setImageResource(R.drawable.book_default)
            return
        }

        lifecycleScope.launch(Dispatchers.Main) {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    val uri = Uri.parse(albumArtURL)
                    if (albumArtURL.startsWith("content://") || albumArtURL.startsWith("file://")) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val source =
                                ImageDecoder.createSource(requireContext().contentResolver, uri)
                            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                                decoder.setTargetSize(800, 800)
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                        }
                    } else {
                        val filePath =
                            if (albumArtURL.startsWith("file://")) albumArtURL.substring(7) else albumArtURL
                        ImageUtils.decodeSampledBitmapFromFile(filePath, 800, 800)
                    }
                }

                if (loadGeneration != coverLoadGeneration) return@launch
                if (bitmap != null) {
                    coverImg.setImageBitmap(bitmap)
                } else {
                    coverImg.setImageResource(R.drawable.book_default)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                if (loadGeneration == coverLoadGeneration) {
                    coverImg.setImageResource(R.drawable.book_default)
                }
            }
        }
    }

    /**
     * Unified "Cast to a device" dialog: lists discovered Sonos speakers and
     * Google Cast / Chromecast devices together. Selecting Sonos routes playback
     * through [com.krossreg.frostbooksplayer.core.SonosMixingAudioPlayer]; selecting a
     * Cast device hands off to the existing Cast session flow.
     */
    private fun showCastDeviceDialog() {
        val ctx = context ?: return
        // Make sure CastContext + the session listener are ready before the user can
        // pick a device, so the resulting session is actually caught.
        player.ensureCastInitialized()
        val dialogView = layoutInflater.inflate(R.layout.dialog_cast_devices, null)
        val recycler = dialogView.findViewById<RecyclerView>(R.id.deviceList)
        val progress = dialogView.findViewById<ProgressBar>(R.id.scanProgress)
        val statusText = dialogView.findViewById<TextView>(R.id.castStatusText)
        val emptyText = dialogView.findViewById<TextView>(R.id.emptyText)
        val scanButton = dialogView.findViewById<Button>(R.id.scanButton)

        recycler.layoutManager = LinearLayoutManager(ctx)

        val router = MediaRouter.getInstance(ctx.applicationContext)
        val selector = MediaRouteSelector.Builder()
            .addControlCategory(
                CastMediaControlIntent.categoryForCast(
                    CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID
                )
            )
            .build()

        val sonosTargets = mutableListOf<CastTarget>()
        var dialog: AlertDialog? = null
        var scanInProgress = false
        var connectionInProgress = false
        var connectionErrorVisible = false
        var pendingCastRouteId: String? = null
        var pendingCastTargetName: String? = null
        val connectionHandler = Handler(Looper.getMainLooper())

        fun updateDialogProgress() {
            progress.visibility =
                if (scanInProgress || connectionInProgress) View.VISIBLE else View.GONE
            scanButton.isEnabled = !connectionInProgress
            when {
                connectionInProgress -> {
                    statusText.setTextColor(ctx.getColor(R.color.colorTextSecondary))
                    statusText.text = getString(
                        R.string.connecting_to_cast_device,
                        pendingCastTargetName.orEmpty(),
                    )
                    statusText.visibility = View.VISIBLE
                }
                scanInProgress -> {
                    statusText.setTextColor(ctx.getColor(R.color.colorTextSecondary))
                    statusText.setText(R.string.scanning_for_cast_devices)
                    statusText.visibility = View.VISIBLE
                }
                !connectionErrorVisible -> {
                    statusText.text = ""
                    statusText.visibility = View.GONE
                }
            }
        }

        fun showConnectionFailure(errorCode: Int? = null) {
            if (!connectionInProgress) return
            val targetName = pendingCastTargetName ?: getString(R.string.cast_to_device)
            connectionInProgress = false
            connectionErrorVisible = true
            pendingCastRouteId = null
            pendingCastTargetName = null
            connectionHandler.removeCallbacksAndMessages(null)
            updateDialogProgress()
            statusText.setTextColor(ctx.getColor(android.R.color.holo_red_dark))
            statusText.text = getString(R.string.cast_connection_failed, targetName)
            statusText.visibility = View.VISIBLE
            recycler.isEnabled = true
            Log.w("CASTDBG", "Cast connection to $targetName failed; error=$errorCode")
            Toast.makeText(
                ctx,
                getString(R.string.cast_connection_failed, targetName),
                Toast.LENGTH_LONG,
            ).show()
        }

        fun finishCastConnection() {
            if (!connectionInProgress) return
            connectionInProgress = false
            connectionHandler.removeCallbacksAndMessages(null)
            updateCastButton()
            dialog?.dismiss()
        }

        val dialogCastSessionListener = object : SessionManagerListener<CastSession> {
            override fun onSessionStarted(session: CastSession, sessionId: String) {
                if (player.attachToCurrentCastSession()) finishCastConnection()
                else showConnectionFailure()
            }

            override fun onSessionStartFailed(session: CastSession, error: Int) {
                showConnectionFailure(error)
            }

            override fun onSessionStarting(session: CastSession) {
                if (connectionInProgress) updateDialogProgress()
            }

            override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                if (player.attachToCurrentCastSession()) finishCastConnection()
                else showConnectionFailure()
            }

            override fun onSessionResumeFailed(session: CastSession, error: Int) {
                showConnectionFailure(error)
            }

            override fun onSessionResuming(session: CastSession, sessionId: String) {
                if (connectionInProgress) updateDialogProgress()
            }

            override fun onSessionEnded(session: CastSession, error: Int) {
                updateCastButton()
            }

            override fun onSessionEnding(session: CastSession) = Unit

            override fun onSessionSuspended(session: CastSession, reason: Int) {
                updateCastButton()
            }
        }

        val castSessionManager = runCatching {
            CastContext.getSharedInstance(ctx).sessionManager.also {
                it.addSessionManagerListener(dialogCastSessionListener, CastSession::class.java)
            }
        }.onFailure {
            Log.w("CASTDBG", "Unable to observe Cast connection state", it)
        }.getOrNull()

        val adapter = CastDeviceAdapter castClick@ { target ->
            if (connectionInProgress) return@castClick
            when (target) {
                is CastTarget.Sonos -> {
                    player.switchToSonosPlayer(target.device)
                    updateCastButton()
                    Toast.makeText(ctx, "Casting to ${target.title}", Toast.LENGTH_SHORT).show()
                    dialog?.dismiss()
                }

                is CastTarget.Cast -> {
                    // Explicit user action: a fresh hand-off is intended even if a
                    // previous Cast session was abandoned after a failure — clear
                    // the flag so onSessionStarted hands off instead of stopping it.
                    player.onCastUserInitiated()
                    connectionInProgress = true
                    connectionErrorVisible = false
                    pendingCastRouteId = target.route.id
                    pendingCastTargetName = target.title
                    recycler.isEnabled = false
                    updateDialogProgress()
                    connectionHandler.postDelayed(
                        { showConnectionFailure() },
                        CAST_CONNECTION_TIMEOUT_MILLIS,
                    )
                    val sameAsSelected = router.selectedRoute.id == target.route.id
                    Log.d(
                        "CASTDBG",
                        "Cast tapped: target=${target.route.id} selected=${router.selectedRoute.id} " +
                                "same=$sameAsSelected connState=${target.route.connectionState}"
                    )
                    if (sameAsSelected) {
                        // Route is already selected, so selectRoute() is ignored
                        // ("Ignoring attempt to select selected route") and no fresh
                        // session/onSessionStarted fires. Attach to the live session
                        // directly; if there isn't a usable one, drop the stale
                        // selection so the framework can start a clean session.
                        if (player.attachToCurrentCastSession()) {
                            finishCastConnection()
                        } else {
                            Log.d("CASTDBG", "No session; unselect + reselect")
                            runCatching {
                                router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
                                router.selectRoute(target.route)
                            }.onFailure {
                                Log.w("CASTDBG", "Unable to reselect Cast route", it)
                                showConnectionFailure()
                            }
                        }
                    } else {
                        Log.d("CASTDBG", "selectRoute(target)")
                        runCatching {
                            router.selectRoute(target.route) // onSessionStarted hands off
                        }.onFailure {
                            Log.w("CASTDBG", "Unable to select Cast route", it)
                            showConnectionFailure()
                        }
                    }
                }

                CastTarget.Disconnect -> {
                    player.disconnectRemotePlayback()
                    updateCastButton()
                    dialog?.dismiss()
                }
            }
        }
        recycler.adapter = adapter

        fun castRoutes(): List<CastTarget> = router.routes
            .filter { it.matchesSelector(selector) && !it.isDefault && it.isEnabled }
            .map { CastTarget.Cast(it) }

        fun refreshList() {
            val merged = mutableListOf<CastTarget>()
            if (player.isCastingToSonos() || player.isCastingToGoogleCast()) {
                merged.add(CastTarget.Disconnect)
            }
            merged.addAll(sonosTargets)
            merged.addAll(castRoutes())
            adapter.submit(merged)
            emptyText.visibility =
                if (merged.isEmpty() && !scanInProgress && !connectionInProgress) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
        }

        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = refreshList()
            override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = refreshList()
            override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) {
                refreshList()
                if (
                    connectionInProgress &&
                    route.id == pendingCastRouteId &&
                    route.connectionState == MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTING
                ) {
                    updateDialogProgress()
                }
            }
        }
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)

        fun scanSonos() {
            scanInProgress = true
            updateDialogProgress()
            emptyText.visibility = View.GONE
            lifecycleScope.launch {
                val found = SonosDiscoveryManager.discover(ctx)
                sonosTargets.clear()
                sonosTargets.addAll(found.map { CastTarget.Sonos(it.device, it.name) })
                scanInProgress = false
                updateDialogProgress()
                refreshList()
            }
        }

        scanButton.setOnClickListener { scanSonos() }

        dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.cast_to_device)
            .setView(dialogView)
            //.setNeutralButton(R.string.enter_ip_manually) { _, _ -> showManualIpDialog() }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                connectionHandler.removeCallbacksAndMessages(null)
                router.removeCallback(callback)
                castSessionManager?.removeSessionManagerListener(
                    dialogCastSessionListener,
                    CastSession::class.java,
                )
            }
            .create()

        refreshList()   // show Cast routes immediately
        scanSonos()     // discover Sonos in the background
        dialog.show()
    }

    /** Manual fallback: connect to a Sonos speaker by IP when SSDP discovery
     *  finds nothing (some OEM Wi-Fi stacks silently drop multicast). */
    private fun showManualIpDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "192.168.1.50"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.enter_ip_manually)
            .setView(input)
            .setPositiveButton(R.string.msg_connect) { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    player.switchToSonosPlayer(SonosDiscoveryManager.fromIp(ip))
                    Toast.makeText(ctx, "Casting to $ip", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updatePlaybackSpeedButton() {
        val button = view?.findViewById<Button>(R.id.speedButton) ?: return
        val label = java.text.DecimalFormat("0.##'x'").format(player.getPlaybackSpeed())
        if (button.text.toString() != label) button.text = label
        val description = getString(R.string.playback_speed_current, label)
        if (button.contentDescription != description) button.contentDescription = description
    }

    private fun showSpeedDialog() {
        if (player.isCastingToSonos()) {
            Toast.makeText(context, R.string.msg_playback_speed_isn_t_supported_on_sonos, Toast.LENGTH_SHORT).show()
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<Slider>(R.id.slider)
        val valueText = dialogView.findViewById<TextView>(R.id.sliderValue)

        val currentSpeed = player.getPlaybackSpeed()
        slider.valueFrom = 0.5f
        slider.valueTo = 3.0f
        slider.stepSize = 0.05f

        val speedStepSize = slider.stepSize
        if (speedStepSize > 0) {
            val steps = Math.round((currentSpeed - slider.valueFrom) / speedStepSize)
            slider.value = (slider.valueFrom + steps * speedStepSize).coerceIn(slider.valueFrom, slider.valueTo)
        } else {
            slider.value = currentSpeed.coerceIn(0.5f, 3.0f)
        }

        valueText.text = String.format(Locale.getDefault(), "%.2fx", slider.value)

        slider.addOnChangeListener { _, value, _ ->
            valueText.text = String.format(Locale.getDefault(), "%.2fx", value)
        }

        AlertDialog.Builder(context)
            .setTitle(R.string.msg_playback_speed)
            .setView(dialogView)
            .setPositiveButton(R.string.msg_set) { _, _ ->
                player.setPlaybackSpeed(slider.value)
                updatePlaybackSpeedButton()
                val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit { putFloat("default_speed", slider.value) }
                Toast.makeText(context, "Speed set to ${String.format(Locale.getDefault(), "%.2fx", slider.value)}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.msg_cancel, null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<Slider>(R.id.slider)
        val valueText = dialogView.findViewById<TextView>(R.id.sliderValue)
        val endOfChapterButton = dialogView.findViewById<Button>(R.id.endOfChapterButton)

        slider.valueFrom = 0f
        slider.valueTo = 120f
        slider.stepSize = 1f
        endOfChapterButton.visibility = View.VISIBLE

        // The slider represents minutes only. End-of-chapter modes have dedicated
        // actions below it, so reopening either mode leaves the minute default at 30.
        val timerActive = player.isSleepTimerActive
        val remainingMillis = player.sleepTimerRemainingMillis
        val initialValue = remainingMillis
            ?.let { Math.ceil(it / 60000.0).toInt().coerceIn(1, 120).toFloat() }
            ?: 30f
        val sleepStepSize = slider.stepSize
        if (sleepStepSize > 0) {
            val steps = Math.round((initialValue - slider.valueFrom) / sleepStepSize)
            slider.value = (slider.valueFrom + steps * sleepStepSize).coerceIn(slider.valueFrom, slider.valueTo)
        } else {
            slider.value = initialValue
        }

        fun labelFor(value: Float): String = when (value) {
            0f -> "Off"
            else -> "${value.toInt()} min"
        }

        valueText.text = labelFor(slider.value)

        slider.addOnChangeListener { _, value, _ ->
            valueText.text = labelFor(value)
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.msg_sleep_timer)
            .setView(dialogView)
            .setPositiveButton(R.string.msg_set) { _, _ ->
                val value = slider.value
                when (value) {
                    0f -> {
                        player.cancelSleepTimer()
                        Toast.makeText(context, R.string.msg_sleep_timer_cancelled, Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        player.setSleepTimer(value.toInt())
                        Toast.makeText(context, "Sleep timer set for ${value.toInt()} minutes", Toast.LENGTH_SHORT).show()
                    }
                }
                updateSleepTimerButton()
            }
            .setNegativeButton(R.string.msg_cancel, null)

        // Offer an explicit cancel action only when a timer is currently running.
        if (timerActive) {
            builder.setNeutralButton(R.string.msg_cancel_timer) { _, _ ->
                player.cancelSleepTimer()
                Toast.makeText(context, R.string.msg_sleep_timer_cancelled, Toast.LENGTH_SHORT).show()
                updateSleepTimerButton()
            }
        }

        val dialog = builder.create()
        endOfChapterButton.setOnClickListener {
            player.setSleepTimerEndOfChapter()
            Toast.makeText(context, R.string.msg_sleep_timer_set_for_end_of_chapter, Toast.LENGTH_SHORT).show()
            updateSleepTimerButton()
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun showExtraOptions() {
        // Label/action pairs rather than a fixed array indexed by position: the Listen & Read
        // entry is absent on 32-bit devices, and positional dispatch would silently shift every
        // action below it.
        val actions = buildList<Pair<String, () -> Unit>> {
            add("View Chapters" to { findNavController().navigate(R.id.navigation_tracks) })
            add("View All Bookmarks" to {
                val currentBook = player.getCurrentBook()
                if (currentBook != null) {
                    val bundle = Bundle().apply {
                        putLong("audioBookId", currentBook.audioBookId)
                    }
                    findNavController().navigate(R.id.navigation_bookmark, bundle)
                } else {
                    findNavController().navigate(R.id.navigation_bookmark)
                }
            })
            add("Mark as Finished" to {
                val book = player.getCurrentBook()
                if (book != null) {
                    viewModel.markBookAsFinished(book.audioBookId, true)
                    Toast.makeText(context, R.string.msg_book_marked_as_finished, Toast.LENGTH_SHORT).show()
                }
            })
            add(getString(R.string.search_cover_online) to { searchAndReplaceCover() })
            if (listenReadCoordinator.isSupported) {
                add(getString(R.string.listen_read_change_book) to { openListenRead(forceSelection = true) })
            }
            add(getString(R.string.btn_cancel) to {})
        }

        AlertDialog.Builder(context)
            .setTitle(R.string.msg_options)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions[which].second()
            }
            .show()
    }

    private fun updateListenReadButton(audioBookId: Long) {
        if (!listenReadCoordinator.isSupported) return
        val button = view?.findViewById<ImageButton>(R.id.listenReadButton) ?: return
        listenReadLinkJob?.cancel()
        listenReadLinkJob = viewLifecycleOwner.lifecycleScope.launch {
            listenReadRepository.observeLinkedEbookId(audioBookId).collect { ebookId ->
                button.isActivated = ebookId != null
                button.imageAlpha = if (ebookId == null) 180 else 255
                button.contentDescription = getString(
                    if (ebookId == null) R.string.listen_read_unlinked else R.string.listen_read_linked,
                )
            }
        }
    }

    private fun openListenRead(forceSelection: Boolean) {
        val book = player.getCurrentBook() ?: run {
            Toast.makeText(context, R.string.no_book_selected, Toast.LENGTH_SHORT).show()
            return
        }
        if (!PremiumEntitlementManager.get(requireContext()).canUsePremiumFeatures) {
            showListenReadIntroDialog()
            return
        }
        if (!listenReadCoordinator.isSupported) {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.listen_read)
                .setMessage(R.string.listen_read_unsupported)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val linked = if (forceSelection) null else listenReadRepository.linkedEbook(book.audioBookId)
                ?: audiobookshelfDao.ebookForAudiobook(book.audioBookId)?.also { associated ->
                    // An Audiobookshelf item that ships both the audio and an EPUB: adopt its
                    // ebook as the link instead of asking the user to pick one.
                    listenReadRepository.setLink(book.audioBookId, associated.id)
                }
            if (linked == null) {
                findNavController().navigate(
                    R.id.navigation_ebooks,
                    Bundle().apply {
                        putLong("select_for_audio_book_id", book.audioBookId)
                        putString("select_for_audio_book_title", book.name)
                        putString("select_for_audio_book_author", book.author)
                    },
                )
            } else {
                openOrDownloadAudiobookshelfEbook(linked, audiobookshelfDownloads, ebookDao) { ebook ->
                    findNavController().navigate(
                        R.id.navigation_ebook_reader,
                        Bundle().apply {
                            putInt("ebook_id", ebook.id)
                            putLong("listen_read_audiobook_id", book.audioBookId)
                        },
                    )
                }
            }
        }
    }

    /** Explains what Listen & Read offers before the Premium paywall is shown. */
    private fun showListenReadIntroDialog() {
        val premium = PremiumEntitlementManager.get(requireContext())
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.listen_read)
            .setMessage(R.string.listen_read_premium_intro)
            .setPositiveButton(R.string.listen_read_premium_unlock) { _, _ ->
                premium.showPaywall(requireActivity(), "Listen & Read")
            }
            .setNegativeButton(R.string.not_now, null)
            .show()
    }

    private fun searchAndReplaceCover() {
        val book = player.getCurrentBook()
        if (book == null) {
            Toast.makeText(context, R.string.no_book_selected, Toast.LENGTH_SHORT).show()
            return
        }

        val appContext = requireContext().applicationContext
        Toast.makeText(context, R.string.searching_cover_online, Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val coverBytes = withContext(Dispatchers.IO) {
                CoverApi(appContext).getBookCoverImageBytes(
                    bookName = book.name,
                    author = book.author,
                    forceRefresh = true,
                )
            }
            if (coverBytes == null) {
                Toast.makeText(context, R.string.cover_search_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            val storedCover = withContext(Dispatchers.IO) {
                try {
                    val contentKey = Integer.toUnsignedString(coverBytes.contentHashCode(), 16)
                    val coverFile = File(
                        appContext.filesDir,
                        "square_covers/audiobook_${book.audioBookId}_${SquareCoverArt.FILE_VERSION}.$contentKey.jpg",
                    )
                    val sourceArchive = File(
                        appContext.filesDir,
                        "cover_sources/audiobook_${book.audioBookId}.original",
                    )
                    val generated = SquareCoverArt.generateIfNeeded(
                        coverBytes,
                        coverFile,
                        sourceArchive,
                    )
                    val bytes = generated?.bytes ?: coverBytes
                    val file = generated?.file ?: coverFile.apply {
                        parentFile?.mkdirs()
                        writeBytes(bytes)
                    }
                    repository.updateBookImage(book.audioBookId, bytes, file.absolutePath)
                    val saved = repository.getAudioBookById(book.audioBookId)?.book
                    if (saved?.imageURL == file.absolutePath && saved.image.isEmpty()) {
                        file.absolutePath
                    } else {
                        null
                    }
                } catch (error: Exception) {
                    Log.e("PlayerFragment", "Unable to save internet cover", error)
                    null
                }
            }

            if (storedCover == null) {
                Toast.makeText(context, R.string.cover_search_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }

            AudioRecyclerAdapter.invalidateBookCover(book.audioBookId)
            if (player.getCurrentBook()?.audioBookId == book.audioBookId) {
                book.albumArt = null
                book.albumArtURL = storedCover
                player.activeBook = book
                loadCover(storedCover)
            }
            Toast.makeText(context, R.string.cover_updated, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPause() {
        super.onPause()
        listenReadLinkJob?.cancel()
        player.removePlayListener(this)
        player.removeStateListener(this)
        sleepUpdateHandler.removeCallbacks(sleepUpdateRunnable)
        skipResetHandler.removeCallbacks(resetSkipBackwardRunnable)
        skipResetHandler.removeCallbacks(resetSkipForwardRunnable)
        skipBackwardSequence.reset()
        skipForwardSequence.reset()
        try {
            MediaRouter.getInstance(requireContext().applicationContext)
                .removeCallback(castDiscoveryCallback)
        } catch (_: Exception) {}
    }

    override fun onDestroyView() {
        if (::playButtonAnimator.isInitialized) playButtonAnimator.dispose()
        super.onDestroyView()
    }

    /**
     * Reflects the sleep timer in the toolbar button: tints it as "active" while a
     * timer is armed and overlays the whole-minutes remaining (fixed-duration timers
     * only; end-of-chapter shows the active tint without a countdown).
     */
    private fun updateSleepTimerButton() {
        if (!::sleepBtn.isInitialized || !::sleepCountdown.isInitialized) return
        if (player.isSleepTimerActive) {
            sleepBtn.setColorFilter(requireContext().getColor(R.color.colorAccentGold))
            val remaining = player.sleepTimerRemainingMillis
            if (remaining != null) {
                val minutes = Math.ceil(remaining / 60000.0).toInt().coerceAtLeast(1)
                sleepCountdown.text = minutes.toString()
                sleepCountdown.visibility = View.VISIBLE
                // Use the Z-less icon so the number isn't drawn over the "Z" glyph.
                sleepBtn.setImageResource(R.drawable.ic_sleeptimer_ring)
            } else {
                sleepCountdown.visibility = View.GONE
                sleepBtn.setImageResource(R.drawable.ic_sleeptimer)
            }
        } else {
            sleepBtn.clearColorFilter()
            sleepCountdown.visibility = View.GONE
            sleepBtn.setImageResource(R.drawable.ic_sleeptimer)
        }
    }

    /** Mirrors the sleep-timer active treatment while playback is remote. */
    private fun updateCastButton() {
        if (!::castBtn.isInitialized) return
        if (player.isCastingToGoogleCast() || player.isCastingToSonos()) {
            castBtn.setColorFilter(requireContext().getColor(R.color.colorAccentGold))
        } else {
            castBtn.clearColorFilter()
        }
    }

    private fun updateSkipButtonValues() {
        if (!::skipBackwardBtn.isInitialized || !::skipForwardBtn.isInitialized ||
            !::skipBackwardValue.isInitialized || !::skipForwardValue.isInitialized
        ) return
        resetSkipButtonAppearance(skipBackwardBtn, skipBackwardValue, "skip_backward", 15)
        resetSkipButtonAppearance(skipForwardBtn, skipForwardValue, "skip_forward", 30)
    }

    private fun setSkipButtonTriggered(button: ImageButton, value: TextView) {
        val triggeredColor = requireContext().getColor(R.color.colorSkipTriggered)
        button.setColorFilter(triggeredColor)
        value.setTextColor(triggeredColor)
    }

    private fun resetSkipButtonAppearance(
        button: ImageButton,
        value: TextView,
        preferenceKey: String,
        defaultValue: Int
    ) {
        button.clearColorFilter()
        value.setTextColor(requireContext().getColor(R.color.color_accent))
        updateSkipButtonValue(value, preferenceKey, defaultValue)
    }

    private fun updateSkipButtonValue(view: TextView, preferenceKey: String, defaultValue: Int) {
        view.text = formatSkipDuration(getConfiguredSkipSeconds(preferenceKey, defaultValue).toLong())
    }

    private fun getConfiguredSkipSeconds(preferenceKey: String, defaultValue: Int): Int =
        requireContext().getSharedPreferences(
            getString(R.string.preferences_open_books),
            Context.MODE_PRIVATE
        ).getInt(preferenceKey, defaultValue)

    private fun showBookmarkOptions() {
        val options = arrayOf("Add Bookmark", "View All Bookmarks", "Cancel")
        AlertDialog.Builder(context)
            .setTitle(R.string.msg_bookmarks)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddBookmarkDialog()
                    1 -> openBookmarks()
                }
            }
            .show()
    }

    private fun showAddBookmarkDialog() {
        val editText = EditText(context)
        editText.hint = "Add a note (optional)"
        editText.inputType = InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle(R.string.msg_add_bookmark)
            .setView(editText)
            .setPositiveButton(R.string.msg_save) { _, _ ->
                val note = editText.text.toString()
                addBookmark(note)
            }
            .setNegativeButton(R.string.msg_cancel, null)
            .show()
    }

    private fun addBookmark(note: String) {
        val currentBook = player.getCurrentBook() ?: return
        val currentFile = player.getCurrentFile() ?: return
        val currentPosition = player.getCurrentPosition()

        val bookmark = Bookmark(
            audioBookId = currentBook.audioBookId,
            audioFileId = currentFile.path,
            timestamp = currentPosition,
            note = note,
            chapterIndex = currentBook.audioFileList.indexOf(currentFile)
        )

        viewModel.insertBookmark(Bookmark.Companion.toEntity(bookmark))

        Toast.makeText(
            context,
            "Bookmark saved at ${formatTime(currentPosition)}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openBookmarks() {
        val currentBook = player.getCurrentBook() ?: return
        findNavController().navigate(
            R.id.navigation_bookmark,
            Bundle().apply { putLong("audioBookId", currentBook.audioBookId) }
        )
    }

    private fun dismissWithAnimation() {
        val root = view ?: return

        root.animate()
            .translationY(root.height.toFloat())
            .setDuration(100)
            .setInterpolator(AccelerateInterpolator(1.5f))
            .withEndAction {
                if (isAdded) findNavController().popBackStack()
            }
            .start()

    }

    companion object {
        private const val STATE_POSITION_LOCKED = "position_locked"
        private const val CAST_CONNECTION_TIMEOUT_MILLIS = 15_000L

        @JvmStatic
        fun newInstance() = PlayerFragment()
    }

    override fun onProgressUpdate(
        file: AudioFile,
        book: AudioBook,
        elapsedTime: Float,
        duration: Float,
        totalElapsedTime: Float,
        totalDuration: Float
    ) {
        if (!isAdded) return

        activity?.runOnUiThread {
            if (isSeeking) return@runOnUiThread

            // Progress callbacks cross from the player thread to main. If a chapter
            // or book changes while a callback is queued, discard that old callback
            // instead of trying to smooth its value. Valid resume/seek jumps must be
            // rendered immediately; smoothing them made the book bar crawl from zero
            // while the chapter bar already showed the restored position.
            if (player.getCurrentBook()?.audioBookId != book.audioBookId) {
                return@runOnUiThread
            }
            val activeFile = player.getCurrentFile()
            if (activeFile != null &&
                (activeFile.path != file.path || activeFile.startTimeMs != file.startTimeMs)
            ) {
                return@runOnUiThread
            }

            val displayedTotalElapsed = totalElapsedTime.coerceIn(0f, totalDuration.coerceAtLeast(0f))

            // Global Progress
            progressBar.max = totalDuration.toInt()
            progressBar.progress = displayedTotalElapsed.toInt()
            trackStart.text = formatTime(displayedTotalElapsed)
            trackEnd.text = "-" + formatTime((totalDuration - displayedTotalElapsed).coerceAtLeast(0f))

            // Chapter Progress (real values)
            chapterTitle.text = file.name
            chapterProgressBar.max = duration.toInt()
            chapterProgressBar.progress = elapsedTime.toInt().coerceAtMost(duration.toInt().coerceAtLeast(0))
            chapterStart.text = formatTime(elapsedTime.coerceAtLeast(0f))
            chapterEnd.text = "-" + formatTime((duration - elapsedTime).coerceAtLeast(0f))
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        activity?.runOnUiThread {
            updateUI(book, player.state)
            updateListenReadButton(book.audioBookId)
            chapterTitle.text = file.name
            chapterProgressBar.max = file.durationinSecs.toInt()
        }
    }

    override fun onStateChanged(state: State) {
        activity?.runOnUiThread {
            updateUI(player.getCurrentBook(), state)
            updateCastButton()
        }
    }

    private fun updateChapterUIFromTotal(totalProgress: Int) {
        val book = player.getCurrentBook() ?: return
        var remaining = totalProgress.toFloat()
        for (file in book.audioFileList) {
            if (remaining < file.durationinSecs) {
                chapterProgressBar.max = file.durationinSecs.toInt()
                chapterProgressBar.progress = remaining.toInt()
                chapterStart.text = formatTime(remaining)
                chapterEnd.text = "-" + formatTime(file.durationinSecs - remaining)
                chapterTitle.text = file.name
                return
            }
            remaining -= file.durationinSecs
        }

        // Fallback for end of book
        book.audioFileList.lastOrNull()?.let { lastFile ->
            chapterProgressBar.max = lastFile.durationinSecs.toInt()
            chapterProgressBar.progress = lastFile.durationinSecs.toInt()
            chapterStart.text = formatTime(lastFile.durationinSecs)
            chapterEnd.text = "-0:00"
            chapterTitle.text = lastFile.name
        }
    }

    private fun updateTotalUIFromChapter(chapterProgress: Int) {
        val book = player.getCurrentBook() ?: return
        val currentFile = player.getCurrentFile() ?: return
        val totalElapsed = player.calculateTotalElapsed(book, currentFile, chapterProgress.toFloat())
        progressBar.progress = totalElapsed.toInt()
        trackStart.text = formatTime(totalElapsed)
        trackEnd.text = "-" + formatTime(progressBar.max.toFloat() - totalElapsed)
    }

    private fun formatTime(seconds: Float): String {
        // Restored remote books can briefly report positions past the known duration;
        // negative values rendered as garbage glyphs in the remaining-time labels.
        val totalSeconds = seconds.coerceAtLeast(0f).toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60

        return if (hours > 0) {
            String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format(Locale.getDefault(), "%d:%02d", minutes, secs)
        }
    }
}
