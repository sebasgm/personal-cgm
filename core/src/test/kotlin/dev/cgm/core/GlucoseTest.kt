package dev.cgm.core

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes

class GlucoseUnitTest {
    @Test
    fun `mmol conversion and formatting`() {
        assertEquals("112", GlucoseUnit.MGDL.format(112.0))
        assertEquals("6.2", GlucoseUnit.MMOLL.format(112.0))
    }

    @Test
    fun `mgdl is the storage unit and round trips`() {
        val mmol = GlucoseUnit.MMOLL.from(180.0)
        assertEquals(180.0, mmol * GlucoseUnit.MGDL_PER_MMOLL, 0.01)
    }
}

class GlucoseThresholdsTest {
    private val t = GlucoseThresholds()

    @Test
    fun `classifies all five zones`() {
        assertEquals(Zone.URGENT_LOW, t.classify(50.0))
        assertEquals(Zone.LOW, t.classify(65.0))
        assertEquals(Zone.IN_RANGE, t.classify(120.0))
        assertEquals(Zone.HIGH, t.classify(220.0))
        assertEquals(Zone.VERY_HIGH, t.classify(311.0))
    }

    @Test
    fun `defaults to the account in-range band over issue defaults`() {
        val fromAccount = t.withAccountTargets(targetLow = 70.0, targetHigh = 180.0)
        assertEquals(70.0, fromAccount.lowMgdl)
        assertEquals(180.0, fromAccount.highMgdl)
        // Urgent-low and very-high have no API equivalent and must survive.
        assertEquals(55.0, fromAccount.urgentLowMgdl)
        assertEquals(240.0, fromAccount.veryHighMgdl)
    }

    @Test
    fun `keeps its own defaults when the account supplies nothing`() {
        val unchanged = t.withAccountTargets(null, null)
        assertEquals(t, unchanged)
    }

    @Test
    fun `fraction is clamped for the ranged-value complication`() {
        assertEquals(0f, t.fraction(40.0))
        assertEquals(1f, t.fraction(400.0))
        assertEquals(0.5f, t.fraction(125.0), 0.001f)
    }

    @Test
    fun `repairs out-of-order boundaries instead of rejecting them`() {
        // What a half-finished edit in Settings looks like.
        val broken = GlucoseThresholds(
            urgentLowMgdl = 200.0,
            lowMgdl = 70.0,
            highMgdl = 180.0,
            veryHighMgdl = 240.0,
        ).sanitised()

        assertTrue(broken.urgentLowMgdl < broken.lowMgdl)
        assertTrue(broken.lowMgdl < broken.highMgdl)
        assertTrue(broken.highMgdl < broken.veryHighMgdl)
    }

    @Test
    fun `zone helpers group lows and highs`() {
        assertTrue(Zone.URGENT_LOW.isLow && Zone.LOW.isLow)
        assertTrue(Zone.HIGH.isHigh && Zone.VERY_HIGH.isHigh)
        assertTrue(!Zone.IN_RANGE.needsAttention)
        assertTrue(Zone.VERY_HIGH.needsAttention)
    }
}

class FreshnessTest {
    private val policy = FreshnessPolicy()
    private val now = 1_800_000_000_000L

    private fun readingAgedMinutes(m: Int) =
        GlucoseReading(valueMgdl = 100.0, timestampMillis = now - m.minutes.inWholeMilliseconds)

    @Test
    fun `freshness comes from the clock not from fetch success`() {
        // 2.9 min is the worst age observed on a healthy feed, so 3 must be FRESH.
        assertEquals(Freshness.FRESH, policy.evaluate(readingAgedMinutes(3), now))
        assertEquals(Freshness.AGING, policy.evaluate(readingAgedMinutes(7), now))
        assertEquals(Freshness.STALE, policy.evaluate(readingAgedMinutes(30), now))
    }

    @Test
    fun `only fresh is trustworthy`() {
        assertTrue(Freshness.FRESH.isTrustworthy)
        assertTrue(!Freshness.AGING.isTrustworthy)
        assertTrue(!Freshness.STALE.isTrustworthy)
    }

    @Test
    fun `next transition lets callers schedule instead of poll`() {
        val r = readingAgedMinutes(2)
        assertEquals(3.minutes, policy.nextTransition(r, now))
        assertEquals(null, policy.nextTransition(readingAgedMinutes(60), now))
    }
}

class WatchPayloadTest {
    private val now = 1_800_000_000_000L

    private fun history(n: Int) = (0 until n).map {
        GlucoseReading(valueMgdl = 100.0 + it, timestampMillis = now - (n - it) * 60_000L)
    }

    @Test
    fun `round trips through the wire format`() {
        val payload = WatchPayload(
            snapshot = GlucoseSnapshot(
                reading = GlucoseReading(112.0, now, TrendArrow.RISING),
                unit = GlucoseUnit.MMOLL,
                delta = GlucoseDelta(7.0, 5 * 60_000L),
            ),
            history = history(10),
            sentAtMillis = now,
            sequence = 3,
        )
        val decoded = WatchPayload.decode(payload.encode())
        assertEquals(payload, decoded)
        assertEquals(TrendArrow.RISING, decoded.snapshot.reading.trend)
    }

    @Test
    fun `payload stays small enough for the data layer`() {
        val payload = WatchPayload(
            snapshot = GlucoseSnapshot(GlucoseReading(112.0, now)),
            history = WatchPayload.downsample(history(500)),
            sentAtMillis = now,
        )
        // Well under the Data Layer's 100KB item cap, with room to grow.
        assertTrue(payload.encode().size < 8_000, "payload was ${payload.encode().size} bytes")
    }

    @Test
    fun `downsample keeps the newest reading`() {
        val full = history(500)
        val thinned = WatchPayload.downsample(full)
        assertTrue(thinned.size <= WatchPayload.MAX_HISTORY_POINTS)
        assertEquals(full.last(), thinned.last())
        assertNotEquals(full.size, thinned.size)
    }

    @Test
    fun `downsample leaves short history untouched`() {
        val short = history(5)
        assertEquals(short, WatchPayload.downsample(short))
    }

    private fun payload(
        readingAtMillis: Long,
        sentAtMillis: Long = readingAtMillis,
        sequence: Long = 0,
    ) = WatchPayload(
        snapshot = GlucoseSnapshot(GlucoseReading(112.0, readingAtMillis)),
        sentAtMillis = sentAtMillis,
        sequence = sequence,
    )

    @Test
    fun `a newer reading supersedes an older one`() {
        assertTrue(payload(now).supersedes(payload(now - 60_000)))
    }

    @Test
    fun `an older reading never supersedes a newer one`() {
        assertFalse(payload(now - 60_000).supersedes(payload(now)))
    }

    @Test
    fun `the same payload twice is refused`() {
        assertFalse(payload(now).supersedes(payload(now)))
    }

    @Test
    fun `the same reading sent again supersedes, because the doses may have moved`() {
        val held = payload(now, sentAtMillis = now)
        val resent = payload(now, sentAtMillis = now + 30_000)
        assertTrue(resent.supersedes(held))
    }

    @Test
    fun `a restarted phone is not locked out`() {
        // The phone's sequence counter lives in its polling service, so it goes
        // back to 1 whenever that process restarts. This used to be the ordering
        // key, which meant a restart made every later payload look old and the
        // receiver refused all of them for good — a frozen complication and a
        // frozen relay, with the phone polling perfectly the whole time.
        val beforeRestart = payload(now, sentAtMillis = now, sequence = 207)
        val afterRestart = payload(now + 60_000, sentAtMillis = now + 60_000, sequence = 1)
        assertTrue(afterRestart.supersedes(beforeRestart))
    }

    @Test
    fun `a phone whose clock was corrected is not locked out`() {
        // sentAtMillis is the phone's wall clock and can be moved by an NTP
        // correction or by hand. The reading's own timestamp is what orders.
        val held = payload(now, sentAtMillis = now + 60L * 60 * 1000)
        val next = payload(now + 60_000, sentAtMillis = now + 60_000)
        assertTrue(next.supersedes(held))
    }
}

class SnapshotTest {
    @Test
    fun `formats delta in display unit with sign`() {
        val s = GlucoseSnapshot(
            reading = GlucoseReading(112.0, 0L),
            unit = GlucoseUnit.MGDL,
            delta = GlucoseDelta(-7.0, 5 * 60_000L),
        )
        // The span is always shown: readings arrive about once a minute while the
        // delta spans five, so a bare number invites being read against the
        // previous value on screen, which it is not measured from.
        assertEquals("-7 / 5m", s.formattedDelta())
        assertEquals("112", s.formattedValue())
    }
}

class PollSchedulerTest {
    private val scheduler = PollScheduler()

    @Test
    fun `polls at the base interval while readings are current`() {
        assertEquals(60_000L, scheduler.nextDelayMillis(PollOutcome.Success(readingAgeMillis = 90_000)))
    }

    @Test
    fun `backs off when the sensor has clearly gone away`() {
        val outcome = PollOutcome.Success(readingAgeMillis = 40.minutes.inWholeMilliseconds)
        assertEquals(300_000L, scheduler.nextDelayMillis(outcome))
    }

    @Test
    fun `stops entirely on a fatal outcome`() {
        assertEquals(null, scheduler.nextDelayMillis(PollOutcome.Fatal))
    }

    @Test
    fun `obeys Retry-After instead of its own backoff curve`() {
        val outcome = PollOutcome.Transient(retryAfterMillis = 120_000)
        assertEquals(120_000L, scheduler.nextDelayMillis(outcome, consecutiveFailures = 1))
    }

    @Test
    fun `backs off exponentially and then caps`() {
        val t = PollOutcome.Transient()
        assertEquals(30_000L, scheduler.nextDelayMillis(t, consecutiveFailures = 1))
        assertEquals(60_000L, scheduler.nextDelayMillis(t, consecutiveFailures = 2))
        assertEquals(120_000L, scheduler.nextDelayMillis(t, consecutiveFailures = 3))
        assertEquals(300_000L, scheduler.nextDelayMillis(t, consecutiveFailures = 9))
        assertEquals(300_000L, scheduler.nextDelayMillis(t, consecutiveFailures = 99))
    }
}

class DeltaCalculatorTest {
    private val now = 1_800_000_000_000L

    private fun reading(minutesAgo: Int, value: Double) =
        GlucoseReading(valueMgdl = value, timestampMillis = now - minutesAgo * 60_000L)

    private val current = reading(0, 120.0)

    @Test
    fun `prefers the reading closest to five minutes back`() {
        val history = listOf(
            reading(15, 80.0),
            reading(5, 110.0),
            reading(1, 118.0),
        )
        val delta = DeltaCalculator.compute(current, history)!!
        assertEquals(10.0, delta.valueMgdl)
        assertEquals(5 * 60_000L, delta.spanMillis)
        assertTrue(delta.isConventional)
    }

    @Test
    fun `falls back to a coarse span and flags it as unconventional`() {
        // What LibreLinkUp's ~15-minute graphData actually offers.
        val delta = DeltaCalculator.compute(current, listOf(reading(15, 80.0)))!!
        assertEquals(40.0, delta.valueMgdl)
        assertEquals(15 * 60_000L, delta.spanMillis)
        assertTrue(!delta.isConventional, "a 15-minute span must not pass as a 5-minute delta")
    }

    @Test
    fun `refuses to report a delta over a uselessly long span`() {
        assertEquals(null, DeltaCalculator.compute(current, listOf(reading(45, 80.0))))
    }

    @Test
    fun `ignores readings at or after the current one`() {
        val history = listOf(reading(-5, 200.0), reading(0, 120.0))
        assertEquals(null, DeltaCalculator.compute(current, history))
    }

    @Test
    fun `normalises a coarse delta onto the five-minute convention`() {
        val delta = GlucoseDelta(valueMgdl = 45.0, spanMillis = 15 * 60_000L)
        assertEquals(15.0, delta.normalisedPerFiveMinutes(), 0.001)
    }

    @Test
    fun `labels an unconventional span in the formatted output`() {
        val snapshot = GlucoseSnapshot(
            reading = current,
            delta = GlucoseDelta(40.0, 15 * 60_000L),
        )
        assertEquals("+40 / 15m", snapshot.formattedDelta())
    }

    @Test
    fun `returns null when there is no history at all`() {
        assertEquals(null, DeltaCalculator.compute(current, emptyList()))
    }
}

class StatisticsTest {
    private val now = 1_800_000_000_000L
    private val dayAgo = now - 24 * 60 * 60 * 1000L
    private val thresholds = GlucoseThresholds()

    private fun series(values: List<Double>, spacingMinutes: Int = 5): List<GlucoseReading> =
        values.mapIndexed { i, v ->
            GlucoseReading(
                valueMgdl = v,
                timestampMillis = dayAgo + i * spacingMinutes * 60_000L,
            )
        }

    @Test
    fun `splits time across zones`() {
        val stats = StatisticsCalculator.compute(
            series(listOf(50.0, 65.0, 120.0, 120.0, 220.0, 300.0)),
            thresholds, dayAgo, now,
        )
        assertEquals(6, stats.readingCount)
        assertEquals(2.0 / 6, stats.timeInRange!!, 0.001)
        assertEquals(1.0 / 6, stats.zoneFractions[Zone.URGENT_LOW]!!, 0.001)
        assertEquals(1.0 / 6, stats.zoneFractions[Zone.VERY_HIGH]!!, 0.001)
    }

    @Test
    fun `zone fractions sum to one`() {
        val stats = StatisticsCalculator.compute(
            series(listOf(50.0, 90.0, 120.0, 200.0, 300.0)), thresholds, dayAgo, now,
        )
        assertEquals(1.0, stats.zoneFractions.values.sum(), 0.001)
    }

    @Test
    fun `reports low coverage when the window is mostly empty`() {
        // One hour of readings inside a 24-hour window.
        val stats = StatisticsCalculator.compute(
            series(List(12) { 120.0 }), thresholds, dayAgo, now,
        )
        assertTrue(stats.coverage < 0.1, "coverage was ${stats.coverage}")
        assertTrue(!stats.isReliable, "a mostly-empty window must not read as reliable")
    }

    @Test
    fun `reports high coverage when the window is full`() {
        // 5-minute readings across the whole day.
        val stats = StatisticsCalculator.compute(
            series(List(288) { 120.0 }), thresholds, dayAgo, now,
        )
        assertTrue(stats.coverage > 0.95, "coverage was ${stats.coverage}")
        assertTrue(stats.isReliable)
    }

    @Test
    fun `coverage survives irregular cadence`() {
        // A day recovered from LibreLinkUp's 15-minute graph is a day of data,
        // not a third of one. Measured against 5-minute buckets it could never
        // score above 33%, which is what made ninety days read far emptier than
        // forty-five of the same history.
        val stats = StatisticsCalculator.compute(
            series(List(96) { 120.0 }, spacingMinutes = 15), thresholds, dayAgo, now,
        )
        assertTrue(stats.coverage > 0.95, "coverage was ${stats.coverage}")
        assertTrue(stats.isReliable)
    }

    @Test
    fun `whole percentages add up to one hundred`() {
        // Eight readings: four in range and one in each of the other four bands,
        // so every band is an exact 12.5% or 50%. Rounded one at a time they all
        // round up and the column totals 102.
        val stats = StatisticsCalculator.compute(
            series(listOf(50.0, 65.0, 120.0, 120.0, 120.0, 120.0, 220.0, 300.0)),
            thresholds, dayAgo, now,
        )
        assertEquals(100, stats.zonePercents.values.sum())
        assertEquals(50, stats.zonePercents[Zone.IN_RANGE])
    }

    @Test
    fun `whole percentages are exhaustive over any split`() {
        // Not only the awkward one above: no split of a window may print a column
        // that fails to add up.
        (1..60).forEach { inRange ->
            val values = List(inRange) { 120.0 } +
                List(60 - inRange) { if (it % 3 == 0) 50.0 else if (it % 3 == 1) 65.0 else 300.0 }
            val stats = StatisticsCalculator.compute(
                series(values), thresholds, dayAgo, now,
            )
            assertEquals(100, stats.zonePercents.values.sum(), "split at $inRange")
        }
    }

    @Test
    fun `a band never entered is left at zero`() {
        val stats = StatisticsCalculator.compute(
            series(listOf(120.0, 120.0, 130.0)), thresholds, dayAgo, now,
        )
        assertEquals(0, stats.zonePercents[Zone.URGENT_LOW])
        assertEquals(100, stats.zonePercents[Zone.IN_RANGE])
    }

    @Test
    fun `days with data counts days rather than scaling coverage`() {
        // Ten minutes of readings on each of three days inside a four-day window,
        // which is 0.5% of the window's time and three of its four days. Scaling
        // coverage would have called it nought days.
        val fourDays = 4 * 24 * 60 * 60 * 1000L
        val start = now - fourDays
        val readings = (0..2).flatMap { day ->
            (0..1).map { i ->
                GlucoseReading(
                    valueMgdl = 120.0,
                    timestampMillis = start + day * 24 * 60 * 60 * 1000L + i * 5 * 60_000L,
                )
            }
        }
        val stats = StatisticsCalculator.compute(readings, thresholds, start, now)
        assertEquals(3, stats.daysWithData)
        assertTrue(stats.coverage < 0.02, "coverage was ${stats.coverage}")
    }

    @Test
    fun `days with data never exceeds the window`() {
        val stats = StatisticsCalculator.compute(
            series(List(288) { 120.0 }), thresholds, dayAgo, now,
        )
        assertEquals(1, stats.daysWithData)
    }

    @Test
    fun `empty window yields empty stats not a crash`() {
        val stats = StatisticsCalculator.compute(emptyList(), thresholds, dayAgo, now)
        assertEquals(GlucoseStatistics.Empty, stats)
        assertEquals(null, stats.timeInRange)
    }

    @Test
    fun `ignores readings outside the window`() {
        val old = GlucoseReading(300.0, dayAgo - 60 * 60 * 1000L)
        val stats = StatisticsCalculator.compute(
            series(listOf(120.0)) + old, thresholds, dayAgo, now,
        )
        assertEquals(1, stats.readingCount)
    }
}

class SensorInfoTest {
    private val now = 1_800_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    @Test
    fun `counts the session day from one`() {
        assertEquals(1, SensorInfo(startedAtMillis = now - 3 * 60 * 60 * 1000L).dayOfSession(now))
        assertEquals(8, SensorInfo(startedAtMillis = now - 7 * day).dayOfSession(now))
    }

    @Test
    fun `flags an expired sensor`() {
        assertTrue(!SensorInfo(startedAtMillis = now - 10 * day).isExpired(now))
        assertTrue(SensorInfo(startedAtMillis = now - 15 * day).isExpired(now))
    }

    @Test
    fun `unknown start is not an expired sensor`() {
        assertEquals(null, SensorInfo().dayOfSession(now))
        assertTrue(!SensorInfo().isExpired(now))
    }
}

class EstimatedA1cTest {
    private fun statsWithMean(mean: Double) = GlucoseStatistics(
        readingCount = 100,
        meanMgdl = mean,
        zoneFractions = emptyMap(),
        coverage = 1.0,
    )

    @Test
    fun `GMI matches the published formula`() {
        // 154 mg/dL is the canonical mean for an A1C of about 7%.
        assertEquals(7.0, statsWithMean(154.0).gmiPercent!!, 0.02)
    }

    @Test
    fun `estimated A1C matches the ADAG relationship`() {
        assertEquals(7.0, statsWithMean(154.0).estimatedA1cPercent!!, 0.02)
    }

    @Test
    fun `both are null without a mean`() {
        assertEquals(null, GlucoseStatistics.Empty.gmiPercent)
        assertEquals(null, GlucoseStatistics.Empty.estimatedA1cPercent)
    }

    @Test
    fun `the two estimates diverge at high means, which is expected`() {
        val s = statsWithMean(300.0)
        assertTrue(s.gmiPercent!! != s.estimatedA1cPercent!!)
        assertTrue(s.gmiPercent!! > 10.0 && s.estimatedA1cPercent!! > 11.0)
    }

    // -- the functions the explanation chart draws ------------------------

    @Test
    fun `the window figures are the standalone formulas, not a second copy`() {
        // The explanation screen draws the formulas over a range, and it must draw
        // the same arithmetic the card reports.
        listOf(70.0, 100.0, 154.0, 200.0, 300.0).forEach { mean ->
            val stats = statsWithMean(mean)
            assertEquals(
                GlucoseStatistics.gmiPercentFor(mean),
                stats.gmiPercent!!,
                1e-12,
                "GMI at $mean",
            )
            assertEquals(
                GlucoseStatistics.estimatedA1cPercentFor(mean),
                stats.estimatedA1cPercent!!,
                1e-12,
                "estimated A1C at $mean",
            )
        }
    }

    @Test
    fun `the agreement point is where the two formulas actually meet`() {
        val mean = GlucoseStatistics.AGREEMENT_MGDL

        assertEquals(
            GlucoseStatistics.gmiPercentFor(mean),
            GlucoseStatistics.estimatedA1cPercentFor(mean),
            1e-9,
            "solved, so they must agree to within rounding",
        )
        // The canonical figure: a mean of about 154 is an A1C of about 7%.
        assertEquals(154.0, mean, 0.5)
        assertEquals(7.0, GlucoseStatistics.gmiPercentFor(mean), 0.02)
    }

    @Test
    fun `the A1C estimate reads low below the agreement point and high above it`() {
        // This is the claim the explanation chart and its caption both make, and the
        // direction is the whole content of it.
        val below = GlucoseStatistics.AGREEMENT_MGDL - 50
        val above = GlucoseStatistics.AGREEMENT_MGDL + 50

        assertTrue(
            GlucoseStatistics.estimatedA1cPercentFor(below) <
                GlucoseStatistics.gmiPercentFor(below),
            "below the crossing the ADAG estimate is the lower of the two",
        )
        assertTrue(
            GlucoseStatistics.estimatedA1cPercentFor(above) >
                GlucoseStatistics.gmiPercentFor(above),
            "above it, the higher",
        )
    }

    @Test
    fun `both formulas are straight lines, which is what the chart shows`() {
        // Equal steps in mean glucose must produce equal steps in both figures. If
        // either published relationship were ever replaced by a curve this fails,
        // which is the point: the chart samples the functions rather than drawing
        // two segments, so it would bend with them.
        fun steps(formula: (Double) -> Double): List<Double> =
            (70..290 step 20).map { formula((it + 20).toDouble()) - formula(it.toDouble()) }

        listOf(
            "GMI" to GlucoseStatistics::gmiPercentFor,
            "estimated A1C" to GlucoseStatistics::estimatedA1cPercentFor,
        ).forEach { (name, formula) ->
            val deltas = steps(formula)
            deltas.forEach { assertEquals(deltas.first(), it, 1e-9, "$name is linear") }
        }
    }
}

class AccessibilityPreferencesTest {

    @Test
    fun `defaults to the legibility font rather than the dyslexia one`() {
        // Deliberate: the evidence favours unambiguous glyphs over weighted
        // bottoms, and this app is mostly digits read at a glance.
        assertEquals(ReadingFont.HYPERLEGIBLE, AccessibilityPreferences.Default.font)
    }

    @Test
    fun `clamps every adjustment into a readable range`() {
        val wild = AccessibilityPreferences(
            textScale = 9f,
            letterSpacingEm = 5f,
            lineSpacing = 0.1f,
        ).sanitised()

        assertEquals(AccessibilityPreferences.MAX_TEXT_SCALE, wild.textScale)
        assertEquals(AccessibilityPreferences.MAX_LETTER_SPACING_EM, wild.letterSpacingEm)
        assertEquals(1f, wild.lineSpacing)
    }

    @Test
    fun `leaves sensible values alone`() {
        val fine = AccessibilityPreferences(textScale = 1.2f, letterSpacingEm = 0.05f)
        assertEquals(fine, fine.sanitised())
    }
}

class WatchPayloadDosesTest {
    private val now = 1_800_000_000_000L

    private fun payload(doses: List<InsulinDose>) = WatchPayload(
        snapshot = GlucoseSnapshot(GlucoseReading(160.0, now)),
        sentAtMillis = now,
        recentDoses = doses,
    )

    @Test
    fun `carries doses across the wire`() {
        val doses = listOf(
            InsulinDose(kind = InsulinKind.BOLUS, units = 4.0, givenAtMillis = now - 900_000),
            InsulinDose(kind = InsulinKind.BASAL, units = 12.0, givenAtMillis = now - 7_200_000),
        )
        val decoded = WatchPayload.decode(payload(doses).encode())
        assertEquals(doses, decoded.recentDoses)
        assertEquals(InsulinKind.BOLUS, decoded.recentDoses.first().kind)
    }

    @Test
    fun `no doses is the default, not an error`() {
        assertEquals(emptyList(), WatchPayload.decode(payload(emptyList()).encode()).recentDoses)
    }

    @Test
    fun `a payload with doses still fits comfortably`() {
        val many = (0 until 20).map {
            InsulinDose(kind = InsulinKind.BOLUS, units = 3.5, givenAtMillis = now - it * 600_000L)
        }
        val full = payload(many).copy(
            history = WatchPayload.downsample(
                (0 until 500).map { GlucoseReading(120.0, now - it * 60_000L) }
            )
        )
        assertTrue(full.encode().size < 10_000, "payload was ${full.encode().size} bytes")
    }

    /**
     * The glucose a dose was given at stays on the phone.
     *
     * Older watch builds parse this payload strictly, so an unknown key in it is
     * not a field they ignore — it is a watch that stops showing glucose entirely.
     * The watch has no use for the figure either: it carries recent doses to answer
     * "did I already take something", and the glucose it would print beside them is
     * the number already filling its screen.
     */
    @Test
    fun `a dose's glucose is not sent to the watch`() {
        val dose = InsulinDose(
            kind = InsulinKind.BOLUS,
            units = 4.0,
            givenAtMillis = now - 900_000,
            glucoseMgdl = 184.0,
        )
        val wire = payload(listOf(dose)).encode().decodeToString()

        assertFalse("glucoseMgdl" in wire)
        assertFalse("184" in wire)
        assertNull(WatchPayload.decode(wire.toByteArray()).recentDoses.single().glucoseMgdl)
    }

    @Test
    fun `an older payload without doses still decodes`() {
        // Forwards compatibility: the watch may run a build older than the phone's.
        val legacy = """{"snapshot":{"reading":{"v":160.0,"t":$now}},"sentAtMillis":$now}"""
        assertEquals(emptyList(), WatchPayload.decode(legacy.toByteArray()).recentDoses)
    }
}

class DeltaLabellingTest {
    private val now = 1_800_000_000_000L

    private fun snapshot(deltaMgdl: Double, spanMinutes: Int) = GlucoseSnapshot(
        reading = GlucoseReading(160.0, now),
        delta = GlucoseDelta(deltaMgdl, spanMinutes * 60_000L),
    )

    @Test
    fun `every delta states its span, including the usual five minutes`() {
        assertEquals("+14 / 5m", snapshot(14.0, 5).formattedDelta())
        assertEquals("-3 / 5m", snapshot(-3.0, 5).formattedDelta())
        assertEquals("+40 / 15m", snapshot(40.0, 15).formattedDelta())
    }

    @Test
    fun `a delta is not the difference from the previous reading`() {
        // The case that caused the confusion: the value rose from 150 to 160 while
        // the delta reads negative, because five minutes ago it was 163.
        val history = listOf(
            GlucoseReading(163.0, now - 5 * 60_000L),
            GlucoseReading(150.0, now - 60_000L),
        )
        val current = GlucoseReading(160.0, now)
        val delta = DeltaCalculator.compute(current, history)!!

        assertEquals(-3.0, delta.valueMgdl, 0.001)
        assertEquals(5 * 60_000L, delta.spanMillis)
        // Against the previous reading it would have been +10, which is a
        // different and much noisier question.
        assertEquals(10.0, current.valueMgdl - history.last().valueMgdl, 0.001)
    }

    @Test
    fun `mmol deltas keep their span too`() {
        val s = GlucoseSnapshot(
            reading = GlucoseReading(160.0, now),
            unit = GlucoseUnit.MMOLL,
            delta = GlucoseDelta(18.0182, 5 * 60_000L),
        )
        assertEquals("+1.0 / 5m", s.formattedDelta())
    }
}
