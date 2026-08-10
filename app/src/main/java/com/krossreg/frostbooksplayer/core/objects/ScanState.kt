package com.krossreg.frostbooksplayer.core.objects

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * App-wide library-scan state.
 *
 * `isScanning` is true while a [com.krossreg.frostbooksplayer.core.LibraryBuilderSAF] scan is actively parsing
 * folders and writing books to the DB. A single indeterminate progress bar in
 * [com.krossreg.frostbooksplayer.MainActivity] is bound to it so the bar is
 * visible across the whole app for the *real* duration of a scan (replacing
 * the old fixed-2-second timer and the per-fragment bars).
 *
 * [scanResults] emits the number of newly-added books when a scan completes,
 * so the UI can post a "N books added" snackbar (or a "Scan complete" toast
 * when nothing was added).
 *
 * Uses a counter rather than a boolean so overlapping scans (cold-start scan +
 * pull-to-refresh, etc.) don't prematurely clear the flag: the bar stays up
 * until the last outstanding scan completes.
 */
object ScanState {

    private val activeScans = AtomicInteger(0)
    private val _isScanning = MutableStateFlow(false)

    /** True while at least one scan is in progress. */
    val isScanning: StateFlow<Boolean> = _isScanning

    private val _scanResults = MutableSharedFlow<Int>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** Emits the count of newly-added books each time a scan finishes. */
    val scanResults: SharedFlow<Int> = _scanResults.asSharedFlow()

    /** Called when a scan begins. Must be paired with [stop]. */
    fun start() {
        if (activeScans.incrementAndGet() > 0) _isScanning.value = true
    }

    /** Called when a scan ends (in a `finally` so it always runs). */
    fun stop() {
        if (activeScans.decrementAndGet() <= 0) {
            activeScans.set(0)
            _isScanning.value = false
        }
    }

    /** Report the number of books a scan added; called just before [stop]. */
    fun reportResult(added: Int) {
        _scanResults.tryEmit(added)
    }
}
