package dev.cgm.core

import kotlinx.serialization.Serializable
import kotlin.math.floor
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Summary of a window of readings.
 *
 * [coverage] is not decoration. LibreLinkUp cannot backfill history (research
 * §0), so every window longer than about twelve hours is partly empty until the
 * app has been running long enough to fill it. A time-in-range figure computed
 * from six of ninety days is not wrong so much as meaningless, and the UI needs
 * to be able to say so.
 */
@Serializable
data class GlucoseStatistics(
    val readingCount: Int,
    val meanMgdl: Double?,
    /** Fraction of covered time in each zone; sums to 1 when any data exists. */
    val zoneFractions: Map<Zone, Double>,
    /** Fraction of the requested window we actually have data for, 0..1. */
    val coverage: Double,
    /**
     * How many days of the window hold at least one reading.
     *
     * A count, not [coverage] scaled up. The two answer different questions and
     * the screen was answering the wrong one: coverage times the window's length
     * reads as "43.7 of 45 days", which rounds to a whole day missing whenever
     * the gaps add up to a day — even though they were twenty minutes a night
     * spread over every one of the forty-five. A day absent entirely and a day
     * with a gap in it are not the same thing, and only this number can tell
     * them apart.
     */
    val daysWithData: Int = 0,
) {
    val timeInRange: Double? get() = zoneFractions[Zone.IN_RANGE]

    /**
     * The same shares as whole percentages, adding up to exactly 100.
     *
     * Rounding each share on its own does not add up: five bands of 12.5, 12.5,
     * 50, 12.5 and 12.5 per cent each round up, and the screen then showed five
     * numbers totalling 102. The bands are parts of one whole, so they have to be
     * rounded as one — see [zonePercentages].
     */
    val zonePercents: Map<Zone, Int> get() = zonePercentages(zoneFractions)

    /**
     * Glucose Management Indicator, the standardised CGM-derived estimate of
     * A1C: `GMI(%) = 3.31 + 0.02392 x mean mg/dL`.
     *
     * An estimate from sensor data, not a laboratory value, and unreliable below
     * [RELIABLE_COVERAGE] or over less than about 14 days. The UI says so.
     */
    val gmiPercent: Double? get() = meanMgdl?.let(::gmiPercentFor)

    /**
     * Estimated A1C from mean glucose, inverting the ADAG eAG relationship:
     * `A1C(%) = (mean mg/dL + 46.7) / 28.7`.
     *
     * Differs from [gmiPercent] by design — they are two different published
     * estimates of the same thing, and issue #7 asks for both.
     */
    val estimatedA1cPercent: Double? get() = meanMgdl?.let(::estimatedA1cPercentFor)

    /**
     * Below this, clinical guidance treats CGM summary metrics as unreliable.
     * The UI still shows the number, but muted and labelled.
     */
    val isReliable: Boolean get() = coverage >= RELIABLE_COVERAGE

    companion object {
        const val RELIABLE_COVERAGE = 0.70

        val Empty = GlucoseStatistics(0, null, emptyMap(), 0.0, 0)

        /** Below roughly two weeks, GMI and A1C estimates are not meaningful. */
        const val MIN_DAYS_FOR_A1C = 14

        /**
         * GMI for any mean glucose, as a function rather than only of this window.
         *
         * Split out so that the screen explaining the formula can draw it over a
         * range instead of restating the arithmetic in UI code. Two copies of a
         * published constant are two copies that can disagree, and the one on the
         * explanation screen would be the copy nobody checks.
         */
        fun gmiPercentFor(mgdl: Double): Double = 3.31 + 0.02392 * mgdl

        /** The ADAG estimate for any mean glucose. See [gmiPercentFor]. */
        fun estimatedA1cPercentFor(mgdl: Double): Double = (mgdl + 46.7) / 28.7

        /**
         * The mean glucose at which the two estimates agree, about 154 mg/dL.
         *
         * Solved rather than measured: both are straight lines in mean glucose, so
         * they meet exactly once, and where they meet is the one point on the
         * explanation chart worth naming. Either side of it the two disagree in a
         * fixed direction — the ADAG estimate reads lower below it and higher above
         * it — which is the fact the chart exists to show.
         *
         * Derived from the published coefficients rather than written as 154, so it
         * cannot drift from the two functions above.
         */
        val AGREEMENT_MGDL: Double = run {
            // 3.31 + 0.02392 g = (g + 46.7) / 28.7
            val a1cSlope = 1.0 / 28.7
            val a1cIntercept = 46.7 / 28.7
            (a1cIntercept - 3.31) / (0.02392 - a1cSlope)
        }
    }
}

object StatisticsCalculator {

    /**
     * Bucket width for coverage. Counting buckets that contain at least one
     * reading is robust to cadence changes, where counting readings against an
     * expected rate is not — our own polling produces roughly one a minute, but
     * the twelve hours of graph data we start from is fifteen-minute spaced.
     *
     * Fifteen minutes because that is the coarsest cadence the data ever arrives
     * at. At five minutes a stretch recovered from LibreLinkUp's graph could
     * never score better than one bucket in three, so every hour the phone spent
     * asleep and then filled in from history counted as 33% covered when in truth
     * nothing was missing from it. Long windows are mostly made of such stretches,
     * which is why ninety days read far emptier than forty-five of the same data.
     * Erring the other way — one reading standing for its quarter hour — is how
     * "time CGM active" is reckoned for a sensor whose own history is quarter-hourly.
     */
    val COVERAGE_BUCKET_MILLIS = 15.minutes.inWholeMilliseconds

    /** Buckets in a fully recorded hour. Derived, so the two cannot drift apart. */
    val COVERAGE_BUCKETS_PER_HOUR = (1.hours.inWholeMilliseconds / COVERAGE_BUCKET_MILLIS).toInt()

    private val DAY_MILLIS = 24.hours.inWholeMilliseconds

    fun compute(
        readings: List<GlucoseReading>,
        thresholds: GlucoseThresholds,
        windowStartMillis: Long,
        windowEndMillis: Long,
    ): GlucoseStatistics {
        val window = readings.filter {
            it.timestampMillis in windowStartMillis..windowEndMillis
        }
        if (window.isEmpty()) return GlucoseStatistics.Empty

        val byZone = window.groupingBy { thresholds.classify(it.valueMgdl) }.eachCount()
        val total = window.size.toDouble()

        return GlucoseStatistics(
            readingCount = window.size,
            meanMgdl = window.sumOf { it.valueMgdl } / total,
            zoneFractions = byZone.mapValues { (_, count) -> count / total },
            coverage = coverage(window, windowStartMillis, windowEndMillis),
            daysWithData = daysWithData(window, windowStartMillis, windowEndMillis),
        )
    }

    /**
     * Days of the window holding data, counted from the window's own start.
     *
     * Days back from the end rather than calendar days, because the window itself
     * is relative: "45d" means the last 45 × 24 hours, so the denominator the
     * screen prints is 45 of those and the numerator has to be measured the same
     * way. It also needs no time zone, and so cannot disagree with one.
     */
    private fun daysWithData(
        readings: List<GlucoseReading>,
        startMillis: Long,
        endMillis: Long,
    ): Int {
        val span = endMillis - startMillis
        if (span <= 0) return 0
        val windowDays = ((span + DAY_MILLIS - 1) / DAY_MILLIS).toInt()
        return readings
            .map { (it.timestampMillis - startMillis) / DAY_MILLIS }
            .toHashSet()
            .size
            .coerceAtMost(windowDays)
    }

    private fun coverage(
        readings: List<GlucoseReading>,
        startMillis: Long,
        endMillis: Long,
    ): Double {
        val span = endMillis - startMillis
        if (span <= 0) return 0.0

        val totalBuckets = (span / COVERAGE_BUCKET_MILLIS).coerceAtLeast(1)
        val filled = readings
            .map { (it.timestampMillis - startMillis) / COVERAGE_BUCKET_MILLIS }
            .toHashSet()
            .size

        return (filled.toDouble() / totalBuckets).coerceIn(0.0, 1.0)
    }
}

/**
 * Zone shares as whole percentages that add up to exactly 100.
 *
 * The largest-remainder method: floor every share, then hand the percentage
 * points still unspent to the shares that lost the most in the flooring. It is
 * the standard way of apportioning seats, and the only part of it worth arguing
 * about is the tie-break, which is settled here by zone order so that the same
 * figures always produce the same table.
 *
 * Rounding each share on its own cannot work, however carefully it is done: five
 * numbers rounded independently drift by up to two and a half points in total,
 * and a column of percentages that sums to 101 is read — correctly — as the app
 * not being able to add up.
 *
 * Zones with no readings stay at zero and take no part: a band never entered
 * should not be handed a point because another band's remainder was large.
 */
fun zonePercentages(fractions: Map<Zone, Double>): Map<Zone, Int> {
    val present = Zone.entries.mapNotNull { zone ->
        val share = fractions[zone] ?: 0.0
        if (share > 0.0) zone to share else null
    }
    val total = present.sumOf { (_, share) -> share }
    if (total <= 0.0) return Zone.entries.associateWith { 0 }

    val exact = present.map { (zone, share) -> zone to share / total * 100.0 }
    val percents = exact.associate { (zone, value) -> zone to floor(value).toInt() }
        .toMutableMap()

    var unspent = 100 - percents.values.sum()
    exact
        .sortedWith(
            compareByDescending<Pair<Zone, Double>> { (_, value) -> value - floor(value) }
                .thenBy { (zone, _) -> zone.ordinal }
        )
        .forEach { (zone, _) ->
            if (unspent <= 0) return@forEach
            percents[zone] = percents.getValue(zone) + 1
            unspent--
        }

    return Zone.entries.associateWith { percents[it] ?: 0 }
}

/**
 * How a time-in-range figure compares with the clinical target.
 *
 * Exists so the number can be coloured, and coloured by something real. Consensus
 * guidance puts the target at 70% of time between the low and high bounds, and
 * treats sustained time below half as the point where the picture is poor rather
 * than merely imperfect. Those two numbers are the whole scale.
 *
 * Deliberately not a judgement on the person — it is a reading of a statistic, and
 * a statistic computed from partial coverage is muted elsewhere for that reason.
 */
enum class TimeInRangeTarget {
    AT_TARGET,
    BELOW_TARGET,
    WELL_BELOW_TARGET;

    companion object {
        /** Consensus target: 70% of time in range. */
        const val TARGET_FRACTION = 0.70

        /** Below this, guidance stops calling it a near miss. */
        const val POOR_FRACTION = 0.50

        fun of(fraction: Double): TimeInRangeTarget = when {
            fraction >= TARGET_FRACTION -> AT_TARGET
            fraction >= POOR_FRACTION -> BELOW_TARGET
            else -> WELL_BELOW_TARGET
        }
    }
}
