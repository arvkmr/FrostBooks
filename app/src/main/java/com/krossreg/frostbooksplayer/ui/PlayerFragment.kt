package com.krossreg.frostbooksplayer.ui

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import java.io.File
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.krossreg.frostbooksplayer.PlayerInstance
import com.krossreg.frostbooksplayer.R
import com.krossreg.frostbooksplayer.utils.ImageUtils
import android.widget.Button
import android.widget.ProgressBar
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.gms.cast.CastMediaControlIntent
import com.krossreg.frostbooksplayer.core.sonos.SonosDiscoveryManager
import com.krossreg.frostbooksplayer.core.AudioBook
import com.krossreg.frostbooksplayer.core.AudioFile
import com.krossreg.frostbooksplayer.core.PlayListener
import com.krossreg.frostbooksplayer.core.State
import com.krossreg.frostbooksplayer.core.StateListener
import com.krossreg.frostbooksplayer.core.db.AudioRepository
import com.krossreg.frostbooksplayer.core.Bookmark
import dagger.hilt.android.AndroidEntryPoint
import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.krossreg.frostbooksplayer.ui.toAudioBook

/**
 * A simple [Fragment] subclass.
 * Use the [PlayerFragment.newInstance] factory method to
 * create an instance of this fragment.
 */
@AndroidEntryPoint
class PlayerFragment : Fragment(), PlayListener, StateListener {

    private lateinit var player: com.krossreg.frostbooksplayer.core.AudioBookPlayer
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
    @javax.inject.Inject lateinit var repository: AudioRepository
    private lateinit var adapter: BookmarksRecyclerAdapter
    private var isSeeking = false
    private var displayProgress: Float = -1f
    private var lastProgressFileIndex: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onCreate starting")
        super.onCreate(savedInstanceState)
        player = PlayerInstance.getInstance()
        android.util.Log.d("PERF", "PlayerFragment.onCreate finished in ${System.currentTimeMillis() - start}ms")
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onCreateView starting")
        val view = inflater.inflate(R.layout.player_fragment, container, false)
        android.util.Log.d("PERF", "PlayerFragment.onCreateView finished in ${System.currentTimeMillis() - start}ms")
        return view
    }

    private lateinit var stopBtn: ImageButton
    private lateinit var progressBar: SeekBar
    private lateinit var trackStart: TextView
    private lateinit var trackEnd: TextView
    private lateinit var chapterProgressBar: SeekBar
    private lateinit var chapterStart: TextView
    private lateinit var chapterEnd: TextView
    private lateinit var chapterTitle: TextView
    private lateinit var bookTitle: TextView
    private lateinit var author: TextView
    private lateinit var coverImg: ImageView
    private lateinit var sleepBtn: ImageButton
    private lateinit var sleepCountdown: TextView

    private val sleepUpdateHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val sleepUpdateRunnable = object : Runnable {
        override fun run() {
            updateSleepTimerButton()
            sleepUpdateHandler.postDelayed(this, 1000L)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val startOverall = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onViewCreated starting")
        super.onViewCreated(view, savedInstanceState)

        // ... find views ...
        stopBtn = view.findViewById(R.id.stopBtn)
        progressBar = view.findViewById(R.id.progressBar)
        trackStart = view.findViewById(R.id.trackStart)
        trackEnd = view.findViewById(R.id.trackEnd)
        chapterProgressBar = view.findViewById(R.id.chapterProgressBar)
        chapterStart = view.findViewById(R.id.chapterStart)
        chapterEnd = view.findViewById(R.id.chapterEnd)
        chapterTitle = view.findViewById(R.id.chapterTitle)
        bookTitle = view.findViewById(R.id.bookTitle)
        author = view.findViewById(R.id.author)
        coverImg = view.findViewById(R.id.coverImg)

        val backBtn = view.findViewById<ImageButton>(R.id.backBtn)
        val forwardBtn = view.findViewById<ImageButton>(R.id.forwardBtn)
        val leftRotate = view.findViewById<ImageButton>(R.id.leftRotate)
        val rightRotate = view.findViewById<ImageButton>(R.id.rightRotate)
        val bookmarkBtn = view.findViewById<ImageButton>(R.id.bookmark)
        val speedBtn = view.findViewById<ImageButton>(R.id.speedButton)
        sleepBtn = view.findViewById(R.id.sleepTimerButton)
        sleepCountdown = view.findViewById(R.id.sleepTimerCountdown)
        val castBtn = view.findViewById<ImageButton>(R.id.castButton)
        val chaptersBtn = view.findViewById<ImageButton>(R.id.chaptersBtn)
        val downBtn = view.findViewById<ImageButton>(R.id.down)


        // Handle bookId argument properly
        val argBookId = arguments?.getLong("bookId", -1L) ?: -1L
        android.util.Log.d("PERF", "argBookId: $argBookId")
        if (argBookId != -1L) {
            if (player.activeBook?.audioBookId != argBookId) {
                lifecycleScope.launch {
                    val startBookLoad = System.currentTimeMillis()
                    val bookAndFiles = withContext(Dispatchers.IO) {
                        repository.getAudioBookById(argBookId)
                    }
                    android.util.Log.d("PERF", "DB book sync load took ${System.currentTimeMillis() - startBookLoad}ms")
                    if (bookAndFiles != null) {
                        val book = bookAndFiles.toAudioBook()
                        player.activeBook = book
                        
                        val lastFileIndex = book.currentIndex
                        if (lastFileIndex in book.audioFileList.indices) {
                            val lastFile = book.audioFileList[lastFileIndex]
                            player.resumeRestored(lastFile, lastFile.elapsedSeconds)
                        } else if (book.audioFileList.isNotEmpty()) {
                            player.resumeRestored(book.audioFileList[0], 0f)
                        }
                        updateUI(book, player.state)
                    }
                }
            }
        }
        
        adapter = BookmarksRecyclerAdapter()
        adapter.setOnItemClick { bookmark ->
            seekToBookmark(bookmark)
        }
        adapter.setOnDeleteClick { bookmark ->
            deleteBookmark(bookmark)
        }
        adapter.setOnEditClick { bookmark ->
            editBookmark(bookmark)
        }
        
        // Setup button click listeners
        stopBtn.setOnClickListener {
            if (player.state == State.PLAYING) {
                player.pause()
            } else {
                player.play()
            }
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
                displayProgress = -1f
                lastProgressFileIndex = -1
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
                displayProgress = -1f
                lastProgressFileIndex = -1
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
        
        leftRotate.setOnClickListener {
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val skipBackward = sharedPref.getInt("skip_backward", 15)
            player.seekCurrentBookBy(-skipBackward.toFloat())
        }

        rightRotate.setOnClickListener {
            val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
            val skipForward = sharedPref.getInt("skip_forward", 30)
            player.seekCurrentBookBy(skipForward.toFloat())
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
            val navHostFragment = requireActivity().supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? androidx.navigation.fragment.NavHostFragment
            navHostFragment?.navController?.navigate(R.id.navigation_tracks)
        }

        downBtn.setOnClickListener { dismissWithAnimation() }

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dismissWithAnimation()
            }
        })
        android.util.Log.d("PERF", "PlayerFragment.onViewCreated overall took ${System.currentTimeMillis() - startOverall}ms")
    }

    override fun onResume() {
        val start = System.currentTimeMillis()
        android.util.Log.d("PERF", "PlayerFragment.onResume starting")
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
            android.util.Log.w("CASTDBG", "Failed to start cast discovery", e)
        }
        // Refresh UI state on resume
        val currentBook = player.getCurrentBook()
        if (currentBook != null) {
            updateUI(currentBook, player.state)
            val currentFile = player.getCurrentFile()
            if (currentFile != null) {
                val elapsedTime = player.getCurrentPosition()
                val duration = player.getCurrentDuration()
                val totalElapsed = player.currentPlaybackTime
                val totalDuration = player.currentPlayDuration
                onProgressUpdate(currentFile, currentBook, elapsedTime, duration, totalElapsed, totalDuration)
            }
        } else {
            // Handle case where player is opened without a book
            bookTitle.text = getString(R.string.no_book_selected)
            author.text = ""
            coverImg.setImageResource(R.drawable.book_default)
        }
        // Keep the sleep-timer button's active state and countdown in sync.
        sleepUpdateHandler.removeCallbacks(sleepUpdateRunnable)
        sleepUpdateHandler.post(sleepUpdateRunnable)
        android.util.Log.d("PERF", "PlayerFragment.onResume finished in ${System.currentTimeMillis() - start}ms")
    }

    private fun updateUI(book: AudioBook?, state: State) {
        if (book == null || !::progressBar.isInitialized || !::chapterProgressBar.isInitialized) return
        
        bookTitle.text = book.name
        author.text = book.author
        
        // Update play/pause button based on state
        stopBtn.setImageResource(
            if (state == State.PLAYING) R.drawable.ic_btn_stop else R.drawable.ic_btn_play
        )

        val isStalled = state == State.STALLED
        progressBar.isIndeterminate = isStalled
        chapterProgressBar.isIndeterminate = isStalled

        // Enable/disable based on state to prevent seeking while loading
        progressBar.isEnabled = !isStalled
        chapterProgressBar.isEnabled = !isStalled

        // Adjust thumb alpha to hide it during indeterminate state
        if (isStalled) {
            progressBar.thumb?.mutate()?.alpha = 0
            chapterProgressBar.thumb?.mutate()?.alpha = 0
        } else {
            progressBar.thumb?.mutate()?.alpha = 255
            chapterProgressBar.thumb?.mutate()?.alpha = 255
        }

        loadCover(book.albumArtURL)
    }

    private fun loadCover(albumArtURL: String) {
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
                            val source = ImageDecoder.createSource(requireContext().contentResolver, uri)
                            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                                decoder.setTargetSize(800, 800)
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                        }
                    } else {
                        val filePath = if (albumArtURL.startsWith("file://")) albumArtURL.substring(7) else albumArtURL
                        ImageUtils.decodeSampledBitmapFromFile(filePath, 800, 800)
                    }
                }
                
                if (bitmap != null) {
                    coverImg.setImageBitmap(bitmap)
                } else {
                    coverImg.setImageResource(R.drawable.book_default)
                }
            } catch (e: Exception) {
                e.printStackTrace()
                coverImg.setImageResource(R.drawable.book_default)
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

        val adapter = CastDeviceAdapter { target ->
            when (target) {
                is CastTarget.Sonos -> {
                    player.switchToSonosPlayer(target.device)
                    Toast.makeText(ctx, "Casting to ${target.title}", Toast.LENGTH_SHORT).show()
                }
                is CastTarget.Cast -> {
                    val sameAsSelected = router.selectedRoute.id == target.route.id
                    android.util.Log.d(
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
                        if (!player.attachToCurrentCastSession()) {
                            android.util.Log.d("CASTDBG", "No session; unselect + reselect")
                            router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
                            router.selectRoute(target.route)
                        }
                    } else {
                        android.util.Log.d("CASTDBG", "selectRoute(target)")
                        router.selectRoute(target.route) // onSessionStarted hands off
                    }
                }
                CastTarget.Disconnect -> player.switchBackFromSonos()
            }
            dialog?.dismiss()
        }
        recycler.adapter = adapter

        fun castRoutes(): List<CastTarget> = router.routes
            .filter { it.matchesSelector(selector) && !it.isDefault && it.isEnabled }
            .map { CastTarget.Cast(it) }

        fun refreshList() {
            val merged = mutableListOf<CastTarget>()
            if (player.isCastingToSonos()) merged.add(CastTarget.Disconnect)
            merged.addAll(sonosTargets)
            merged.addAll(castRoutes())
            adapter.submit(merged)
            emptyText.visibility =
                if (merged.isEmpty() && progress.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        }

        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = refreshList()
            override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = refreshList()
            override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = refreshList()
        }
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)

        fun scanSonos() {
            progress.visibility = View.VISIBLE
            emptyText.visibility = View.GONE
            lifecycleScope.launch {
                val found = SonosDiscoveryManager.discover(ctx)
                sonosTargets.clear()
                sonosTargets.addAll(found.map { CastTarget.Sonos(it.device, it.name) })
                progress.visibility = View.GONE
                refreshList()
            }
        }

        scanButton.setOnClickListener { scanSonos() }

        dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.cast_to_device)
            .setView(dialogView)
            //.setNeutralButton(R.string.enter_ip_manually) { _, _ -> showManualIpDialog() }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { router.removeCallback(callback) }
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
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.enter_ip_manually)
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    player.switchToSonosPlayer(SonosDiscoveryManager.fromIp(ip))
                    Toast.makeText(ctx, "Casting to $ip", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSpeedDialog() {
        if (player.isCastingToSonos()) {
            Toast.makeText(context, "Playback speed isn't supported on Sonos", Toast.LENGTH_SHORT).show()
            return
        }
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.slider)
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
        
        valueText.text = String.format("%.2fx", slider.value)

        slider.addOnChangeListener { _, value, _ ->
            valueText.text = String.format("%.2fx", value)
        }

        AlertDialog.Builder(context)
            .setTitle("Playback Speed")
            .setView(dialogView)
            .setPositiveButton("Set") { _, _ ->
                player.setPlaybackSpeed(slider.value)
                val sharedPref = requireContext().getSharedPreferences(getString(R.string.preferences_open_books), Context.MODE_PRIVATE)
                sharedPref.edit { putFloat("default_speed", slider.value) }
                Toast.makeText(context, "Speed set to ${String.format("%.2fx", slider.value)}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_slider, null)
        val slider = dialogView.findViewById<com.google.android.material.slider.Slider>(R.id.slider)
        val valueText = dialogView.findViewById<TextView>(R.id.sliderValue)

        slider.valueFrom = 0f
        slider.valueTo = 120f
        slider.stepSize = 1f

        // Pre-fill the slider with the running timer's state, otherwise default to 30 min.
        val timerActive = player.isSleepTimerActive
        val remainingMillis = player.sleepTimerRemainingMillis
        val initialValue = when {
            player.isSleepTimerEndOfChapter -> 120f
            remainingMillis != null -> Math.ceil(remainingMillis / 60000.0).toInt().coerceIn(1, 119).toFloat()
            else -> 30f
        }
        val sleepStepSize = slider.stepSize
        if (sleepStepSize > 0) {
            val steps = Math.round((initialValue - slider.valueFrom) / sleepStepSize)
            slider.value = (slider.valueFrom + steps * sleepStepSize).coerceIn(slider.valueFrom, slider.valueTo)
        } else {
            slider.value = initialValue
        }

        fun labelFor(value: Float): String = when (value) {
            0f -> "Off"
            120f -> "End of Chapter"
            else -> "${value.toInt()} min"
        }

        valueText.text = labelFor(slider.value)

        slider.addOnChangeListener { _, value, _ ->
            valueText.text = labelFor(value)
        }

        val builder = AlertDialog.Builder(context)
            .setTitle("Sleep Timer")
            .setView(dialogView)
            .setPositiveButton("Set") { _, _ ->
                val value = slider.value
                when (value) {
                    0f -> {
                        player.cancelSleepTimer()
                        Toast.makeText(context, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
                    }
                    120f -> {
                        player.setSleepTimerEndOfChapter()
                        Toast.makeText(context, "Sleep timer set for end of chapter", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        player.setSleepTimer(value.toInt())
                        Toast.makeText(context, "Sleep timer set for ${value.toInt()} minutes", Toast.LENGTH_SHORT).show()
                    }
                }
                updateSleepTimerButton()
            }
            .setNegativeButton("Cancel", null)

        // Offer an explicit cancel action only when a timer is currently running.
        if (timerActive) {
            builder.setNeutralButton("Cancel Timer") { _, _ ->
                player.cancelSleepTimer()
                Toast.makeText(context, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
                updateSleepTimerButton()
            }
        }

        builder.show()
    }

    private fun showExtraOptions() {
        val options = arrayOf("View Chapters", "View All Bookmarks", "Mark as Finished", "Go to Library", "Cancel")
        
        AlertDialog.Builder(context)
            .setTitle("Options")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        findNavController().navigate(R.id.navigation_tracks)
                    }
                    1 -> {
                        val currentBook = player.getCurrentBook()
                        if (currentBook != null) {
                            val bundle = Bundle().apply {
                                putLong("audioBookId", currentBook.audioBookId)
                            }
                            findNavController().navigate(R.id.navigation_bookmark, bundle)
                        } else {
                            findNavController().navigate(R.id.navigation_bookmark)
                        }
                    }
                    2 -> {
                        val book = player.getCurrentBook()
                        if (book != null) {
                            viewModel.markBookAsFinished(book.audioBookId, true)
                            Toast.makeText(context, "Book marked as finished", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        val navOptions = androidx.navigation.NavOptions.Builder()
                            .setLaunchSingleTop(true)
                            .setRestoreState(true)
                            .setPopUpTo(findNavController().graph.startDestinationId, inclusive = false, saveState = true)
                            .build()
                        findNavController().navigate(R.id.navigation_bookshelf, null, navOptions)
                    }
                }
            }
            .show()
    }

    override fun onPause() {
        super.onPause()
        player.removePlayListener(this)
        player.removeStateListener(this)
        sleepUpdateHandler.removeCallbacks(sleepUpdateRunnable)
        try {
            MediaRouter.getInstance(requireContext().applicationContext)
                .removeCallback(castDiscoveryCallback)
        } catch (_: Exception) {}
    }

    /**
     * Reflects the sleep timer in the toolbar button: tints it as "active" while a
     * timer is armed and overlays the whole-minutes remaining (fixed-duration timers
     * only; end-of-chapter shows the active tint without a countdown).
     */
    private fun updateSleepTimerButton() {
        if (!::sleepBtn.isInitialized || !::sleepCountdown.isInitialized) return
        if (player.isSleepTimerActive) {
            sleepBtn.setColorFilter(requireContext().getColor(R.color.colorPrimary100))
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

    private fun showBookmarkOptions() {
        val options = arrayOf("Add Bookmark", "View All Bookmarks", "Cancel")
        AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddBookmarkDialog()
                    1 -> showAllBookmarksDialog()
                }
            }
            .show()
    }

    private fun showAddBookmarkDialog() {
        val editText = EditText(context)
        editText.hint = "Add a note (optional)"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Add Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val note = editText.text.toString()
                addBookmark(note)
            }
            .setNegativeButton("Cancel", null)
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

        viewModel.insertBookmark(Bookmark.toEntity(bookmark))

        Toast.makeText(
            context,
            "Bookmark saved at ${formatTime(currentPosition)}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showAllBookmarksDialog() {
        val currentBook = player.getCurrentBook() ?: return
        val bookmarksLiveData = viewModel.getBookmarksForBook(currentBook.audioBookId)

        val dialogView = layoutInflater.inflate(R.layout.dialog_bookmark_list, null)
        val recyclerView = dialogView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.bookmarksRecyclerView)
        recyclerView.layoutManager = LinearLayoutManager(context)
        recyclerView.adapter = adapter

        val dialog = AlertDialog.Builder(context)
            .setTitle("Bookmarks")
            .setView(dialogView)
            .setPositiveButton("Close", null)
            .create()

        dialog.show()

        bookmarksLiveData.observe(viewLifecycleOwner) { bookmarkEntities ->
            adapter.submitList(bookmarkEntities.map { Bookmark.fromEntity(it) })
        }
    }

    private fun seekToBookmark(bookmark: Bookmark) {
        val currentBook = player.getCurrentBook() ?: return
        val targetFile = currentBook.audioFileList.find { it.path == bookmark.audioFileId }
        
        if (targetFile != null) {
            player.resumeFromBookmark(bookmark)
            Toast.makeText(context, "Seeking to bookmark", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteBookmark(bookmark: Bookmark) {
        viewModel.deleteBookmark(Bookmark.toEntity(bookmark))
        Toast.makeText(context, "Bookmark deleted", Toast.LENGTH_SHORT).show()
    }

    private fun editBookmark(bookmark: Bookmark) {
        val editText = EditText(context)
        editText.setText(bookmark.note)
        editText.hint = "Edit note"
        editText.inputType = android.text.InputType.TYPE_CLASS_TEXT

        AlertDialog.Builder(context)
            .setTitle("Edit Bookmark")
            .setView(editText)
            .setPositiveButton("Save") { _, _ ->
                val updatedNote = editText.text.toString()
                val updatedBookmark = bookmark.copy(note = updatedNote)
                viewModel.updateBookmark(Bookmark.toEntity(updatedBookmark))
                Toast.makeText(context, "Bookmark updated", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dismissWithAnimation() {
        val root = view ?: return

        root.animate()
            .translationY(root.height.toFloat())
            .setDuration(100)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
            .withEndAction {
                if (isAdded) findNavController().popBackStack()
            }
            .start()

    }

    companion object {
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

            val currentIndex = book.audioFileList.indexOfFirst {
                it.path == file.path && it.startTimeMs == file.startTimeMs
            }

            // Smooth displayed global progress to prevent the bar from flickering
            // when a stale chapter reference (from an onMediaItemTransition race)
            // produces a wildly incorrect totalElapsedTime.
            if (displayProgress < 0f || currentIndex != lastProgressFileIndex) {
                // Initial load or chapter change — accept the value directly.
                displayProgress = totalElapsedTime
            } else if (totalElapsedTime > displayProgress + 2f) {
                // Same chapter, unreasonably large forward jump — cap at one tick.
                displayProgress += 0.5f
            } else {
                // Normal forward progress or backward correction — accept as-is.
                displayProgress = totalElapsedTime
            }
            lastProgressFileIndex = currentIndex

            // Global Progress (smoothed)
            progressBar.max = totalDuration.toInt()
            progressBar.progress = displayProgress.toInt()
            trackStart.text = formatTime(displayProgress)
            trackEnd.text = "-" + formatTime(totalDuration - displayProgress)

            // Chapter Progress (real values)
            chapterTitle.text = file.name
            chapterProgressBar.max = duration.toInt()
            chapterProgressBar.progress = elapsedTime.toInt()
            chapterStart.text = formatTime(elapsedTime)
            chapterEnd.text = "-" + formatTime(duration - elapsedTime)
        }
    }

    override fun onBookStarted(file: AudioFile, book: AudioBook) {
        activity?.runOnUiThread {
            updateUI(book, player.state)
        }
    }

    override fun onStateChanged(state: State) {
        activity?.runOnUiThread {
            updateUI(player.getCurrentBook(), state)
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
        val totalSeconds = seconds.toInt()
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, secs)
        } else {
            String.format("%d:%02d", minutes, secs)
        }
    }
}
