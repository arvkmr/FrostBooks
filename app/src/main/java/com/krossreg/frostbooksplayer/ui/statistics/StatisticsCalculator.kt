package com.krossreg.frostbooksplayer.ui.statistics

import com.krossreg.frostbooksplayer.core.db.ActivityEventEntity
import com.krossreg.frostbooksplayer.core.db.ActivityTypes
import com.krossreg.frostbooksplayer.core.db.AudioBookAndFiles
import com.krossreg.frostbooksplayer.core.db.EbookEntity
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object StatisticsCalculator {
    private data class Range(val startMs: Long, val endMs: Long)
    private data class Slice(val event: ActivityEventEntity, val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    }

    fun calculate(
        events: List<ActivityEventEntity>,
        audiobooks: List<AudioBookAndFiles>,
        ebooks: List<EbookEntity>,
        period: StatisticsPeriod,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault()
    ): StatisticsUiState {
        val usableEvents = events.filter { it.activeDurationMs > 0L && it.endedAtEpochMs > it.startedAtEpochMs }
        val range = periodRange(period, usableEvents, now, zone)
        val selected = usableEvents.mapNotNull { clip(it, range) }
        val selectedListening = selected.filter { it.event.activityType in ActivityTypes.listening }
        val selectedReading = selected.filter { it.event.activityType == ActivityTypes.EBOOK_READING }
        val lifetimeListening = usableEvents.filter { it.activityType in ActivityTypes.listening }

        val listeningTotal = selectedListening.sumOf { it.durationMs }
        val listeningSessions = selectedListening.map { it.event.sessionId }.distinct().size
        val readingTotal = selectedReading.sumOf { it.durationMs }
        val readingSessions = selectedReading.map { it.event.sessionId }.distinct().size

        val activityDays = activeDays(usableEvents, zone)
        val streaks = streaks(activityDays, now.atZone(zone).toLocalDate())
        val library = libraryState(audiobooks, ebooks)
        val records = listeningRecords(lifetimeListening, zone)

        return StatisticsUiState(
            period = period,
            listeningDurationMs = listeningTotal,
            listeningSessions = listeningSessions,
            listeningBooks = selectedListening.map { "${it.event.activityType}:${it.event.contentId}" }.distinct().size,
            averageListeningSessionMs = if (listeningSessions == 0) 0 else listeningTotal / listeningSessions,
            chartBins = chartBins(period, range, selectedListening, now, zone),
            heatmapCells = heatmap(selectedListening, zone),
            speedBands = speedBands(selectedListening),
            savedBySpeedMs = selectedListening.sumOf {
                (it.durationMs * (it.event.playbackRate - 1f).coerceAtLeast(0f)).toLong()
            },
            readingDurationMs = readingTotal,
            readingSessions = readingSessions,
            readingBooks = selectedReading.map { it.event.contentId }.distinct().size,
            averageReadingSessionMs = if (readingSessions == 0) 0 else readingTotal / readingSessions,
            currentStreakDays = streaks.first,
            bestStreakDays = streaks.second,
            recentActivityDays = (29L downTo 0L).map {
                now.atZone(zone).toLocalDate().minusDays(it) in activityDays
            },
            finishedBooks = library.first,
            inProgressBooks = library.second,
            longestListeningSessionMs = records.longestSessionMs,
            longestListeningSessionEpochDay = records.longestSessionEpochDay,
            mostListeningInDayMs = records.mostInDayMs,
            mostListeningEpochDay = records.mostInDayEpochDay,
            lifetimeListeningMs = lifetimeListening.sumOf { it.activeDurationMs }
        )
    }

    private fun periodRange(
        period: StatisticsPeriod,
        events: List<ActivityEventEntity>,
        now: Instant,
        zone: ZoneId
    ): Range {
        val zNow = now.atZone(zone)
        val start = when (period) {
            StatisticsPeriod.TODAY -> zNow.toLocalDate().atStartOfDay(zone)
            StatisticsPeriod.WEEK -> zNow.toLocalDate().with(DayOfWeek.MONDAY).atStartOfDay(zone)
            StatisticsPeriod.MONTH -> zNow.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
            StatisticsPeriod.YEAR -> zNow.toLocalDate().withDayOfYear(1).atStartOfDay(zone)
            StatisticsPeriod.ALL -> events.minOfOrNull { it.startedAtEpochMs }
                ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().withDayOfYear(1).atStartOfDay(zone) }
                ?: zNow.toLocalDate().withDayOfYear(1).atStartOfDay(zone)
        }
        val end = when (period) {
            StatisticsPeriod.TODAY -> start.plusDays(1)
            StatisticsPeriod.WEEK -> start.plusWeeks(1)
            StatisticsPeriod.MONTH -> start.plusMonths(1)
            StatisticsPeriod.YEAR -> start.plusYears(1)
            StatisticsPeriod.ALL -> maxOf(
                zNow.plusNanos(1_000_000),
                events.maxOfOrNull { it.endedAtEpochMs }
                    ?.let { Instant.ofEpochMilli(it + 1).atZone(zone) }
                    ?: zNow.plusNanos(1_000_000)
            )
        }
        return Range(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
    }

    private fun clip(event: ActivityEventEntity, range: Range): Slice? {
        val start = max(event.startedAtEpochMs, range.startMs)
        val end = min(event.endedAtEpochMs, range.endMs)
        return if (end > start) Slice(event, start, end) else null
    }

    private fun chartBins(
        period: StatisticsPeriod,
        range: Range,
        events: List<Slice>,
        now: Instant,
        zone: ZoneId
    ): List<StatisticsChartBin> {
        val currentDate = now.atZone(zone).toLocalDate()
        val years = if (period == StatisticsPeriod.ALL) {
            val startYear = Instant.ofEpochMilli(range.startMs).atZone(zone).year
            val endYear = Instant.ofEpochMilli(range.endMs - 1).atZone(zone).year
            (startYear..endYear).toList()
        } else emptyList()
        val bins = when (period) {
            StatisticsPeriod.TODAY -> List(24) { hour ->
                StatisticsChartBin(if (hour % 6 == 0) hour.toString() else "", 0)
            }
            StatisticsPeriod.WEEK -> listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
                .map { StatisticsChartBin(it, 0) }
            StatisticsPeriod.MONTH -> List(currentDate.lengthOfMonth()) { index ->
                val day = index + 1
                StatisticsChartBin(if (day == 1 || day % 5 == 0) day.toString() else "", 0)
            }
            StatisticsPeriod.YEAR -> listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
                .map { StatisticsChartBin(it, 0) }
            StatisticsPeriod.ALL -> years.map { StatisticsChartBin(it.toString(), 0) }
        }
        val values = LongArray(bins.size)
        events.forEach { slice ->
            splitByHour(slice.startMs, slice.endMs, zone) { start, end, local ->
                val index = when (period) {
                    StatisticsPeriod.TODAY -> local.hour
                    StatisticsPeriod.WEEK -> ChronoUnit.DAYS.between(
                        Instant.ofEpochMilli(range.startMs).atZone(zone).toLocalDate(),
                        local.toLocalDate()
                    ).toInt()
                    StatisticsPeriod.MONTH -> local.dayOfMonth - 1
                    StatisticsPeriod.YEAR -> local.monthValue - 1
                    StatisticsPeriod.ALL -> years.indexOf(local.year)
                }
                if (index in values.indices) values[index] += end - start
            }
        }
        return bins.mapIndexed { index, bin -> bin.copy(durationMs = values[index]) }
    }

    private fun heatmap(events: List<Slice>, zone: ZoneId): List<StatisticsHeatmapCell> {
        val values = Array(7) { LongArray(24) }
        events.forEach { slice ->
            splitByHour(slice.startMs, slice.endMs, zone) { start, end, local ->
                values[local.dayOfWeek.value - 1][local.hour] += end - start
            }
        }
        val maximum = values.maxOfOrNull { row -> row.maxOrNull() ?: 0L } ?: 0L
        return buildList {
            for (day in 0 until 7) {
                for (hour in 0 until 24) {
                    val duration = values[day][hour]
                    add(
                        StatisticsHeatmapCell(
                            day,
                            hour,
                            duration,
                            if (maximum == 0L) 0f else duration.toFloat() / maximum
                        )
                    )
                }
            }
        }
    }

    private fun speedBands(events: List<Slice>): List<StatisticsSpeedBand> {
        data class Band(val label: String, val matches: (Float) -> Boolean)
        val definitions = listOf(
            Band("<1.0x") { it < 0.995f },
            Band("1.0x") { it in 0.995f..1.005f },
            Band("1.01x–1.49x") { it > 1.005f && it < 1.5f },
            Band("1.5x–1.99x") { it >= 1.5f && it < 2f },
            Band("2.0x–2.49x") { it >= 2f && it < 2.5f },
            Band("2.5x–3.0x") { it >= 2.5f }
        )
        val total = events.sumOf { it.durationMs }
        return definitions.mapNotNull { definition ->
            val duration = events.filter { definition.matches(it.event.playbackRate) }.sumOf { it.durationMs }
            if (duration <= 0L) null else StatisticsSpeedBand(
                definition.label,
                duration,
                if (total == 0L) 0 else ((duration * 100.0) / total).roundToInt()
            )
        }
    }

    private fun activeDays(events: List<ActivityEventEntity>, zone: ZoneId): Set<LocalDate> = buildSet {
        events.forEach { event ->
            splitByDay(event.startedAtEpochMs, event.endedAtEpochMs, zone) { _, _, date -> add(date) }
        }
    }

    private fun streaks(days: Set<LocalDate>, today: LocalDate): Pair<Int, Int> {
        var cursor = if (today in days) today else today.minusDays(1)
        var current = 0
        while (cursor in days) {
            current++
            cursor = cursor.minusDays(1)
        }

        var best = 0
        var run = 0
        var previous: LocalDate? = null
        days.sorted().forEach { day ->
            run = if (previous != null && previous!!.plusDays(1) == day) run + 1 else 1
            best = max(best, run)
            previous = day
        }
        return current to best
    }

    private fun libraryState(
        audiobooks: List<AudioBookAndFiles>,
        ebooks: List<EbookEntity>
    ): Pair<Int, List<StatisticsBookProgress>> {
        val finished = audiobooks.count { it.book.isFinished } + ebooks.count { it.isFinished }
        val inProgress = buildList {
            audiobooks.forEach { item ->
                val elapsed = item.bookFiles.sumOf { it.elapsedSeconds.toDouble() }
                val duration = item.bookFiles.sumOf { it.durationInSecs.toDouble() }
                if (!item.book.isFinished && elapsed > 0.0) {
                    add(
                        StatisticsBookProgress(
                            item.book.name,
                            if (duration > 0.0) ((elapsed / duration) * 100).roundToInt().coerceIn(0, 99) else 0,
                            item.book.lastActivity
                        )
                    )
                }
            }
            ebooks.forEach { ebook ->
                if (!ebook.isFinished && ebook.progressPercent > 0f) {
                    add(
                        StatisticsBookProgress(
                            ebook.name,
                            (ebook.progressPercent * 100).roundToInt().coerceIn(0, 99),
                            ebook.lastActivity
                        )
                    )
                }
            }
        }.sortedByDescending { it.lastActivityEpochMs }
        return finished to inProgress
    }

    private data class Records(
        val longestSessionMs: Long,
        val longestSessionEpochDay: Long?,
        val mostInDayMs: Long,
        val mostInDayEpochDay: Long?
    )

    private fun listeningRecords(events: List<ActivityEventEntity>, zone: ZoneId): Records {
        val sessions = events.groupBy { it.sessionId }
        val longest = sessions.maxByOrNull { (_, parts) -> parts.sumOf { it.activeDurationMs } }
        val longestDuration = longest?.value?.sumOf { it.activeDurationMs } ?: 0L
        val longestDay = longest?.value?.minOfOrNull { it.startedAtEpochMs }
            ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toEpochDay() }

        val perDay = mutableMapOf<LocalDate, Long>()
        events.forEach { event ->
            splitByDay(event.startedAtEpochMs, event.endedAtEpochMs, zone) { start, end, date ->
                perDay[date] = (perDay[date] ?: 0L) + (end - start)
            }
        }
        val most = perDay.maxByOrNull { it.value }
        return Records(longestDuration, longestDay, most?.value ?: 0L, most?.key?.toEpochDay())
    }

    private inline fun splitByHour(
        startMs: Long,
        endMs: Long,
        zone: ZoneId,
        block: (Long, Long, ZonedDateTime) -> Unit
    ) {
        var cursor = startMs
        while (cursor < endMs) {
            val local = Instant.ofEpochMilli(cursor).atZone(zone)
            val next = local.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant().toEpochMilli()
            val partEnd = min(endMs, max(cursor + 1, next))
            block(cursor, partEnd, local)
            cursor = partEnd
        }
    }

    private inline fun splitByDay(
        startMs: Long,
        endMs: Long,
        zone: ZoneId,
        block: (Long, Long, LocalDate) -> Unit
    ) {
        var cursor = startMs
        while (cursor < endMs) {
            val local = Instant.ofEpochMilli(cursor).atZone(zone)
            val next = local.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            val partEnd = min(endMs, max(cursor + 1, next))
            block(cursor, partEnd, local.toLocalDate())
            cursor = partEnd
        }
    }
}
