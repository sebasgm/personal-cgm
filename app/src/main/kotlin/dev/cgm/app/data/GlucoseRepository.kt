package dev.cgm.app.data

import androidx.annotation.StringRes
import dev.cgm.app.R

import android.database.sqlite.SQLiteConstraintException
import dev.cgm.core.BloodTest
import dev.cgm.core.BloodTestOutcome
import dev.cgm.core.GlucoseFusion
import dev.cgm.core.CarbEntry
import dev.cgm.core.ContinuityAnalyzer
import dev.cgm.core.ContinuityReport
import dev.cgm.core.DeltaCalculator
import dev.cgm.core.Freshness
import dev.cgm.core.FreshnessPolicy
import dev.cgm.core.GlucoseDelta
import dev.cgm.core.GlucoseReading
import dev.cgm.core.GlucoseSnapshot
import dev.cgm.core.GlucoseStatistics
import dev.cgm.core.GlucoseThresholds
import dev.cgm.core.InsulinDose
import dev.cgm.core.GlucoseUnit
import dev.cgm.core.HourlyBin
import dev.cgm.core.StatisticsCalculator
import dev.cgm.core.TimeOfDayProfile
import dev.cgm.core.TimeOfDayProfiler
import dev.cgm.core.ThresholdOverrides
import dev.cgm.core.Zone
import dev.cgm.core.GlucoseSourceException
import dev.cgm.core.PollOutcome
import dev.cgm.core.SensorAgreement
import dev.cgm.core.SensorIdentity
import dev.cgm.core.SensorInfo
import dev.cgm.core.RawExport
import dev.cgm.core.Report
import dev.cgm.core.ReportBuilder
import dev.cgm.core.ReportLabels
import dev.cgm.core.ReportFormat
import dev.cgm.core.ReportSpec
import dev.cgm.core.SourceKind
import dev.cgm.core.SourceResult
import dev.cgm.core.TreatmentExport
import dev.cgm.llu.LibreLinkUpCredentials
import dev.cgm.llu.LibreLinkUpSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import java.io.File
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Why the last poll failed, in terms the UI can act on.
 *
 * A resource id rather than a sentence: this is built in the data layer, which has
 * no business holding display text and no localised context to resolve it with. The
 * screen or the notification resolves it, in the app's chosen language.
 */
data class ErrorState(
    @StringRes val messageRes: Int,
    /** True when retrying will not help: the user has to do something. */
    val needsUser: Boolean,
)

data class CgmState(
    val configured: Boolean = false,
    val snapshot: GlucoseSnapshot? = null,
    /** When we last *successfully* reached the API, distinct from reading age. */
    val lastSuccessMillis: Long? = null,
    val error: ErrorState? = null,
    val policy: FreshnessPolicy = FreshnessPolicy.Default,
    val sensor: SensorInfo? = null,
    /**
     * What the account said, before the user's overrides were laid on top.
     *
     * [snapshot]'s thresholds are the effective ones — everything colouring,
     * classifying or alarming reads those. This is kept only so the Ranges screen
     * can say "your account says 70" beside an overridden boundary, and offer to
     * hand it back.
     */
    val accountThresholds: GlucoseThresholds? = null,
    val overrides: ThresholdOverrides = ThresholdOverrides.None,
    /**
     * The unit everything displays in, available before the first reading so that
     * Settings can show and change it on a fresh install.
     */
    val unit: GlucoseUnit = GlucoseUnit.MGDL,
    /** What the account is set to, for "follow my account" to have something to follow. */
    val accountUnit: GlucoseUnit? = null,
    val unitOverride: GlucoseUnit? = null,
) {
    /**
     * Derived from the clock every time it is asked, never cached: a reading does
     * not become stale when a fetch fails, it becomes stale when it gets old.
     */
    fun freshness(nowMillis: Long): Freshness =
        snapshot?.let { policy.evaluate(it.reading, nowMillis) } ?: Freshness.STALE
}

/**
 * Owns the current reading and the history behind it.
 *
 * Deliberately has no scheduling in it — [pollOnce] does exactly one fetch and
 * reports what happened. Deciding when to call it belongs to PollScheduler, so
 * the same repository works under the phone's foreground service today and
 * whatever drives it on the watch later.
 */
class GlucoseRepository(
    private val settings: SecureSettings,
    private val dao: ReadingDao,
    private val rollups: RollupWriter? = null,
    /** Read side of the rollups, for the time-of-day profile. */
    private val rollupDao: HourlyRollupDao? = null,
    private val doseDao: DoseDao,
    private val carbDao: CarbDao,
    private val bloodTestDao: BloodTestDao,
    /** Where sensor identity is kept, so it survives a restart. */
    private val sensorDao: SensorDao,
    /**
     * Directory holding meal photographs.
     *
     * A directory rather than a Context: deleting a file alongside its row is data
     * work, and it does not need the rest of Android to do it.
     */
    private val mealPhotoDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val _state = MutableStateFlow(CgmState())
    val state: StateFlow<CgmState> = _state.asStateFlow()

    /**
     * Every successful fetch, for downstream sinks. Stage 3's watch bridge
     * subscribes here; nothing else needs to change to start feeding the watch.
     */
    private val _results = MutableSharedFlow<SourceResult>(replay = 1, extraBufferCapacity = 8)
    val results: SharedFlow<SourceResult> = _results

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private var source: LibreLinkUpSource? = null
    private var sourceCredentials: LibreLinkUpCredentials? = null

    fun historySince(sinceMillis: Long): Flow<List<GlucoseReading>> =
        dao.observeSince(sinceMillis).asReadings()

    /** A window that has already passed, for browsing back through history. */
    fun historyBetween(startMillis: Long, endMillis: Long): Flow<List<GlucoseReading>> =
        dao.observeBetween(startMillis, endMillis).asReadings()

    fun recentReadings(limit: Int): Flow<List<GlucoseReading>> =
        dao.observeRecent(limit).asReadings()

    // -- insulin doses ------------------------------------------------------

    fun recentDoses(limit: Int): Flow<List<InsulinDose>> =
        doseDao.observeRecent(limit).map { rows -> rows.map(DoseEntity::toDose) }

    /** Doses in a window, for the chart's dose markers later. */
    fun dosesBetween(startMillis: Long, endMillis: Long): Flow<List<InsulinDose>> =
        doseDao.observeBetween(startMillis, endMillis).map { rows -> rows.map(DoseEntity::toDose) }

    /**
     * The glucose to record beside a dose given at [atMillis], or null.
     *
     * A bounded window out of the readings table and the nearest one inside it,
     * rather than `ORDER BY ABS(...)` in SQL: the window is minutes wide, so the
     * query is a short range scan on the primary key and the choosing is left to
     * the one rule in :core that both this and the form's preview go through.
     *
     * Public because the form shows what it is about to save. Asking the same
     * question the same way means the value on screen is the value stored, not an
     * estimate of it.
     */
    suspend fun glucoseNear(atMillis: Long): Double? {
        val window = InsulinDose.GLUCOSE_MATCH_WINDOW_MILLIS
        val near = dao.betweenInclusive(atMillis - window, atMillis + window)
        return InsulinDose.glucoseNear(near.map(ReadingEntity::toReading), atMillis)
    }

    /**
     * Stores a dose, or refuses it.
     *
     * Returns false rather than throwing on an implausible dose: this is called from a
     * form, and a form wants to keep what the user typed and say why, not lose it to
     * an exception.
     *
     * The glucose at the time is attached here rather than on the form, so that
     * every path into the diary records it and none can forget to. Only when the
     * dose arrives without one: a dose that already carries a glucose is being
     * re-saved, and re-resolving it would let an edit a week later overwrite what
     * was true at the injection with whatever the readings say now.
     */
    suspend fun saveDose(dose: InsulinDose): Boolean {
        if (!dose.isPlausible) return false
        val stored =
            if (dose.glucoseMgdl != null) dose
            else dose.copy(glucoseMgdl = glucoseNear(dose.givenAtMillis))
        doseDao.upsert(DoseEntity.from(stored))
        return true
    }

    suspend fun deleteDose(dose: InsulinDose) = doseDao.delete(DoseEntity.from(dose))

    // -- carbohydrates ------------------------------------------------------

    fun recentCarbs(limit: Int): Flow<List<CarbEntry>> =
        carbDao.observeRecent(limit).map { rows -> rows.map(CarbEntity::toEntry) }

    /** Meals in a window, for lining carbohydrates up against a rise on the chart. */
    fun carbsBetween(startMillis: Long, endMillis: Long): Flow<List<CarbEntry>> =
        carbDao.observeBetween(startMillis, endMillis).map { rows -> rows.map(CarbEntity::toEntry) }

    /** Stores a meal, or refuses it. Reports rather than throws, exactly as a dose does. */
    suspend fun saveCarbs(entry: CarbEntry): Boolean {
        if (!entry.isPlausible) return false
        carbDao.upsert(CarbEntity.from(entry))
        return true
    }

    /**
     * Removes a meal, and its photograph with it.
     *
     * The file goes first. An orphaned file is litter that [pruneMealPhotos] will
     * collect; a row pointing at a file that is gone is a broken thumbnail the user
     * sees, so of the two possible half-finished states this picks the quiet one.
     */
    suspend fun deleteCarbs(entry: CarbEntry) {
        MealPhotos.delete(mealPhotoDir, entry.photoName)
        carbDao.delete(CarbEntity.from(entry))
    }

    /**
     * Forget photographs older than the retention window, and sweep orphans.
     *
     * Called on startup beside [ensureRollups]. The meals themselves are untouched
     * — only their pictures expire, because a year-old reading still feeds a
     * pattern while a year-old photo of lunch is bytes nobody will open.
     */
    suspend fun pruneMealPhotos() {
        val cutoff = clock() - MealPhotos.RETENTION_MILLIS
        runCatching {
            carbDao.photoNamesBefore(cutoff).forEach { MealPhotos.delete(mealPhotoDir, it) }
            carbDao.clearPhotosBefore(cutoff)
            MealPhotos.deleteOrphans(mealPhotoDir, carbDao.allPhotoNames().toSet())
        }
    }

    // -- finger-prick tests -------------------------------------------------

    fun recentBloodTests(limit: Int): Flow<List<BloodTest>> =
        bloodTestDao.observeRecent(limit).map { rows -> rows.map(BloodTestEntity::toTest) }

    /** Tests in a window, for the sensor comparison and the chart later. */
    fun bloodTestsBetween(startMillis: Long, endMillis: Long): Flow<List<BloodTest>> =
        bloodTestDao.observeBetween(startMillis, endMillis).map { rows -> rows.map(BloodTestEntity::toTest) }

    /**
     * The strips close enough to [atMillis] to describe the same moment as a reading
     * taken then, read once.
     *
     * For the alarm path, which runs in a service with no flows collected and must not
     * hold one open: a poll asks the question, gets an answer, and is done. The window
     * is the fusion window on both sides, because a strip either side of the reading
     * can be the nearest one.
     */
    suspend fun bloodTestsNear(
        atMillis: Long,
        windowMillis: Long = GlucoseFusion.MATCH_WINDOW_MILLIS,
    ): List<BloodTest> =
        bloodTestDao.between(atMillis - windowMillis, atMillis + windowMillis)
            .map(BloodTestEntity::toTest)

    /**
     * Stores a finger-prick test, reporting what became of it.
     *
     * An outcome rather than a boolean, and never an exception, for the reason
     * [saveDose] returns false: one caller is a form, which wants to keep what was
     * typed and say why it was refused.
     *
     * The other caller will be a meter, and that is what the third outcome is for. A
     * meter hands out its whole numbered history on every connection, so a record
     * already stored arrives again as a matter of routine. Room's upsert resolves the
     * unique index by updating the row with the matching primary key — and a record
     * arriving from a meter has no id yet, so the update matches nothing and the write
     * quietly does nothing at all. Reported as success, that is a collector told it
     * stored something it did not.
     *
     * So the existing row is looked up first and kept when it is there, rather than
     * overwritten: the two copies carry the same reading, and the stored one may have
     * had a note added to it by hand since. The constraint is caught as well as
     * checked, because the check and the write are not one statement — nothing in this
     * app writes tests concurrently today, and a backstop that costs one `runCatching`
     * is cheaper than the assumption.
     */
    suspend fun saveBloodTest(test: BloodTest): BloodTestOutcome {
        if (!test.isPlausible) return BloodTestOutcome.REFUSED

        val meterName = test.meterName
        val sequence = test.meterSequence
        if (test.hasMeterRecord && meterName != null && sequence != null) {
            if (bloodTestDao.byMeterRecord(meterName, sequence) != null) {
                return BloodTestOutcome.DUPLICATE
            }
        }

        return runCatching { bloodTestDao.upsert(BloodTestEntity.from(test)) }
            .fold(
                onSuccess = { BloodTestOutcome.STORED },
                onFailure = { error ->
                    if (error is SQLiteConstraintException && test.hasMeterRecord) {
                        BloodTestOutcome.DUPLICATE
                    } else {
                        throw error
                    }
                },
            )
    }

    suspend fun deleteBloodTest(test: BloodTest) = bloodTestDao.delete(BloodTestEntity.from(test))

    /** How far a meter's numbering has got, as the stored rows know it. */
    suspend fun highestMeterSequence(meterName: String): Int? =
        bloodTestDao.highestSequence(meterName)

    /**
     * How this sensor has agreed with the meter over a window.
     *
     * Queries per test, not the whole window's readings. Ninety days of readings is six
     * figures of rows, and the card needs only the few hundred that sit within the match
     * window of a test. Loading the window and filtering in memory would read all six
     * figures to keep a few hundred, every time the card is drawn.
     */
    suspend fun sensorAgreement(fromMillis: Long, toMillis: Long): SensorAgreement {
        val window = SensorAgreement.MATCH_WINDOW_MILLIS
        // Deeper on the early side than the match window, because each pair also needs
        // the slope at its reading, and a slope is measured against what came before.
        // Fetching only the window would pair every strip correctly and bucket none of
        // them.
        val lookback = window + SensorAgreement.SLOPE_LOOKBACK_MILLIS
        val tests = bloodTestDao.between(fromMillis, toMillis).map(BloodTestEntity::toTest)
        val readings = tests
            .flatMap {
                dao.betweenInclusive(it.takenAtMillis - lookback, it.takenAtMillis + window)
            }
            .distinctBy { it.timestampMillis }
            .map(ReadingEntity::toReading)
        return SensorAgreement.of(tests, readings)
    }

    /**
     * Everything on the device, unsummarised.
     *
     * Reads the readings table directly rather than the hourly rollups the report
     * is built from. That is the point of it: when a report shows a gap, this is
     * the only way to tell whether the readings are missing or merely unsummarised.
     */
    /** The logbook, unsummarised, for the Logbook screen's own export. */
    suspend fun readingsExport(nowMillis: Long = clock()): String = RawExport.readings(
        readings = dao.since(0).map { it.toReading() },
        generatedAtMillis = nowMillis,
    )

    /**
     * The diary over a span, in [format].
     *
     * The whole table is read and then filtered in memory rather than queried by
     * range: a diary is tens of rows a week, the day totals need whole local days
     * which do not line up with a UTC range, and two code paths for one answer is
     * how a total and the entries under it come to disagree.
     */
    suspend fun treatmentsExport(
        fromMillis: Long,
        toMillis: Long,
        zone: ZoneId,
        format: ReportFormat,
        nowMillis: Long = clock(),
    ): String = TreatmentExport.export(
        doses = doseDao.all().map(DoseEntity::toDose),
        carbs = carbDao.all().map(CarbEntity::toEntry),
        fromMillis = fromMillis,
        toMillis = toMillis,
        zone = zone,
        format = format,
        generatedAtMillis = nowMillis,
    )

    /**
     * How complete the last [windowMillis] of history actually is.
     *
     * Diagnostic rather than decorative: a gap here is permanent, so being able
     * to see one is the only way to tell whether the service is really keeping up
     * overnight or merely appearing to.
     */
    suspend fun continuity(windowMillis: Long): ContinuityReport {
        val now = clock()
        val readings = dao.since(now - windowMillis).map { it.toReading() }
        return ContinuityAnalyzer.analyse(readings, now - windowMillis, now)
    }

    /**
     * The shape of a typical day over a window: eight three-hour slices, each with
     * its own spread.
     *
     * Reads the hourly rollups rather than the readings table. That is what the
     * histograms were stored for — percentiles cannot be recovered from a mean and
     * an SD, and a ninety-day window is thousands of rollup rows against hundreds
     * of thousands of readings.
     */
    suspend fun timeOfDayProfile(startMillis: Long, endMillis: Long): TimeOfDayProfile {
        val dao = rollupDao ?: return TimeOfDayProfile.Empty
        val rows = dao.between(startMillis, endMillis)
        return TimeOfDayProfiler.of(
            rows.map {
                HourlyBin(
                    localDate = it.localDate,
                    localHour = it.localHour,
                    bins = it.bins(),
                    readingCount = it.count,
                    coverageBuckets = it.buckets,
                    zoneId = it.zoneId,
                )
            }
        )
    }

    /**
     * A report over [spec], assembled from the hourly rollups.
     *
     * The rollups already hold the distribution each range needs, so a year-long
     * report reads a few thousand summarised rows rather than the hundreds of
     * thousands of readings behind them.
     */
    suspend fun buildReport(
        spec: ReportSpec,
        nowMillis: Long = clock(),
        labels: ReportLabels = ReportLabels.English,
    ): Report {
        val dao = rollupDao
            ?: return ReportBuilder.build(
                spec = spec,
                hours = emptyList(),
                hourStartMillis = { 0 },
                generatedAtMillis = nowMillis,
                labels = labels,
            )

        val rows = dao.between(spec.startMillis, spec.endMillis)
        val starts = rows.associateBy(
            { it.hourStartMillis },
            {
                HourlyBin(
                    localDate = it.localDate,
                    localHour = it.localHour,
                    bins = it.bins(),
                    readingCount = it.count,
                    coverageBuckets = it.buckets,
                    zoneId = it.zoneId,
                )
            },
        )
        val byBin = starts.entries.associate { (start, bin) -> bin to start }

        return ReportBuilder.build(
            spec = spec,
            hours = byBin.keys.toList(),
            hourStartMillis = { byBin.getValue(it) },
            generatedAtMillis = nowMillis,
            labels = labels,
        )
    }

    /** Window statistics, aggregated in SQL so a year-long window stays cheap. */
    suspend fun statistics(
        startMillis: Long,
        endMillis: Long,
        thresholds: GlucoseThresholds,
    ): GlucoseStatistics {
        val row = dao.aggregate(
            startMillis = startMillis,
            endMillis = endMillis,
            urgentLow = thresholds.urgentLowMgdl,
            low = thresholds.lowMgdl,
            high = thresholds.highMgdl,
            veryHigh = thresholds.veryHighMgdl,
            bucketMillis = StatisticsCalculator.COVERAGE_BUCKET_MILLIS,
            dayMillis = DAY_MILLIS,
        )
        if (row.total == 0) return GlucoseStatistics.Empty

        val total = row.total.toDouble()
        val span = endMillis - startMillis
        val expectedBuckets =
            (span / StatisticsCalculator.COVERAGE_BUCKET_MILLIS).coerceAtLeast(1)
        // Rounded up, so a window of 45 days and a minute is still 45 days to
        // compare a day count against rather than 46.
        val windowDays = ((span + DAY_MILLIS - 1) / DAY_MILLIS).toInt().coerceAtLeast(1)

        return GlucoseStatistics(
            readingCount = row.total,
            meanMgdl = row.mean,
            zoneFractions = mapOf(
                Zone.URGENT_LOW to row.urgentLow / total,
                Zone.LOW to row.low / total,
                Zone.IN_RANGE to row.inRange / total,
                Zone.HIGH to row.high / total,
                Zone.VERY_HIGH to row.veryHigh / total,
            ),
            coverage = (row.buckets.toDouble() / expectedBuckets).coerceIn(0.0, 1.0),
            daysWithData = row.days.coerceIn(0, windowDays),
        )
    }

    suspend fun refreshConfiguration() {
        val credentials = settings.credentials()
        val overrides = currentOverrides()
        val unitOverride = currentUnitOverride()
        _state.update {
            it.copy(
                configured = credentials != null,
                policy = currentPolicy(),
                overrides = overrides,
                unitOverride = unitOverride,
            ).withPreferencesApplied(overrides, unitOverride)
        }
    }

    private suspend fun currentPolicy(): FreshnessPolicy =
        runCatching { settings.freshnessPolicy.first() }.getOrDefault(FreshnessPolicy.Default)

    private suspend fun currentOverrides(): ThresholdOverrides =
        runCatching { settings.thresholdOverridesOnce() }.getOrDefault(ThresholdOverrides.None)

    private suspend fun currentUnitOverride(): GlucoseUnit? =
        runCatching { settings.unitOverrideOnce() }.getOrNull()

    /**
     * Take over a boundary, or hand it back to the account with a null value.
     *
     * Applies to the *current* state as well as saving, so the graph recolours
     * while the user's finger is still on the slider rather than at the next poll
     * up to a minute later.
     */
    suspend fun setThresholdOverrides(overrides: ThresholdOverrides) {
        settings.saveThresholdOverrides(overrides)
        _state.update {
            it.copy(overrides = overrides).withPreferencesApplied(overrides, it.unitOverride)
        }
    }

    /**
     * Choose a unit, or pass null to follow the account again.
     *
     * Applied to current state as well as saved, so the whole screen changes unit on
     * the tap rather than at the next poll.
     */
    suspend fun setUnitOverride(unit: GlucoseUnit?) {
        settings.saveUnitOverride(unit)
        _state.update {
            it.copy(unitOverride = unit).withPreferencesApplied(it.overrides, unit)
        }
    }

    /**
     * Put the newest stored reading on screen before any fetch has happened.
     *
     * Without this, a restart shows "--" in the status bar and "——" on Home until a
     * poll succeeds — which on a bad connection can be a long time, while a perfectly
     * good reading from two minutes ago sits in the database. Freshness is still
     * derived from the reading's own age, so a genuinely old one is reported as stale
     * rather than passed off as current.
     *
     * Deliberately does not set [CgmState.lastSuccessMillis]: nothing was fetched.
     * Thresholds come from the defaults plus the user's overrides, because the
     * account's own band is only known after a fetch; the first poll corrects it a
     * moment later.
     */
    suspend fun primeFromStorage() {
        if (_state.value.snapshot != null) return
        val latest = dao.latest()?.toReading() ?: return
        val overrides = currentOverrides()
        val unitOverride = currentUnitOverride()
        val unit = unitOverride ?: GlucoseUnit.MGDL

        _state.update {
            it.copy(
                snapshot = GlucoseSnapshot(
                    reading = latest,
                    thresholds = overrides.applyTo(GlucoseThresholds.Default),
                    unit = unit,
                ),
                overrides = overrides,
                unitOverride = unitOverride,
                unit = unit,
                policy = currentPolicy(),
            )
        }
    }

    /**
     * One pass of the loop. Never throws; failures come back as [PollOutcome].
     *
     * Only one of the sources is polled. A pushed source has nothing to ask for,
     * so this reports on what has already arrived instead — the loop still runs,
     * because the tray icon, the alarms and the freshness clock all depend on it
     * whether or not a reading came from the network.
     */
    suspend fun pollOnce(): PollOutcome = when (settings.sourceKindOnce()) {
        SourceKind.LIBRELINKUP -> pollLibreLinkUp()
        SourceKind.XDRIP -> reportPushed()
    }

    /**
     * What a pushed source's "poll" amounts to: how stale the last push is.
     *
     * Deliberately returns [PollOutcome.Success] while readings are arriving, so
     * the scheduler's own idle logic takes over once they stop. Calling it a
     * failure would start an exponential backoff against a source that has no
     * failure mode — nothing was asked of anyone.
     */
    private fun reportPushed(): PollOutcome {
        val reading = _state.value.snapshot?.reading
            ?: return PollOutcome.Transient(PUSH_IDLE_MILLIS)
        return PollOutcome.Success(reading.ageMillis(clock()).coerceAtLeast(0))
    }

    /**
     * Accepts a reading pushed from elsewhere — currently an xDrip+ broadcast.
     *
     * Runs the same pipeline a fetch does, for the same reason the pipeline is
     * one function: persistence, rollups, delta refinement, threshold overrides
     * and the emit to downstream sinks all have to happen identically, or the
     * watch and the tray would disagree with the chart depending on where the
     * reading came from.
     */
    suspend fun ingest(result: SourceResult): PollOutcome = accept(result)

    private suspend fun pollLibreLinkUp(): PollOutcome {
        val credentials = settings.credentials()
        if (credentials == null) {
            _state.update {
                it.copy(
                    configured = false,
                    error = ErrorState(R.string.err_not_signed_in, needsUser = true),
                )
            }
            return PollOutcome.Fatal
        }

        val client = sourceFor(credentials)

        return try {
            accept(client.fetch())
        } catch (e: GlucoseSourceException) {
            _state.update { it.copy(error = e.toErrorState()) }
            when (e) {
                is GlucoseSourceException.RateLimited -> PollOutcome.Transient(e.retryAfterMillis)
                is GlucoseSourceException.AuthFailed,
                is GlucoseSourceException.AccountActionRequired -> PollOutcome.Fatal
                else -> PollOutcome.Transient()
            }
        }
    }

    /** Everything that happens to a reading once we have it, wherever it came from. */
    private suspend fun accept(fetched: SourceResult): PollOutcome {
        persist(fetched)
        val refined = fetched.withRefinedDelta(refineDelta(fetched))

        // The account's band arrives on every fetch, so the user's overrides
        // have to be re-applied on every fetch or a poll would quietly undo
        // them. Downstream sinks — including the watch bridge — get the
        // effective thresholds, not the account's, so nothing colours a
        // reading differently to the phone.
        val account = refined.snapshot.thresholds
        val overrides = currentOverrides()
        val accountUnit = refined.snapshot.unit
        val unitOverride = currentUnitOverride()
        val result = refined
            .withThresholds(overrides.applyTo(account))
            .withUnit(unitOverride ?: accountUnit)

        val sensor = resolveSensor(result.sensor)

        _state.update {
            it.copy(
                configured = true,
                snapshot = result.snapshot,
                lastSuccessMillis = clock(),
                error = null,
                policy = currentPolicy(),
                sensor = sensor ?: it.sensor,
                accountThresholds = account,
                overrides = overrides,
                unit = unitOverride ?: accountUnit,
                accountUnit = accountUnit,
                unitOverride = unitOverride,
            )
        }
        _results.emit(result)
        return PollOutcome.Success(result.snapshot.reading.ageMillis(clock()))
    }

    /**
     * Settle what sensor is being worn, and for how long it is designed to run.
     *
     * The stored row is the authority on when the session started. The API's
     * activation stamp is only consulted for a serial we have never seen, because
     * LibreLinkUp moves that stamp to the moment of a re-scan: believing it on
     * every poll made a mid-life sensor restart its day count at one, which reads
     * as a sensor having been changed when it has not been.
     */
    private suspend fun resolveSensor(fetched: SensorInfo?): SensorInfo? {
        val lifetime = runCatching { settings.sensorLifetimeDaysOnce() }
            .getOrDefault(SensorInfo.DEFAULT_LIFETIME_DAYS)

        val serial = fetched?.serial
        val storedRow = runCatching {
            if (serial != null) sensorDao.bySerial(serial) else sensorDao.latest()
        }.getOrNull()

        val resolution = SensorIdentity.reconcile(storedRow?.toInfo(), fetched, lifetime)
        val sensor = resolution.sensor ?: return null

        // Only a sensor that names itself can be kept on record; an anonymous one
        // has nothing to key a row on, and inventing a key would merge two
        // sensors into one history.
        val keyed = sensor.serial
        val started = sensor.startedAtMillis
        if (keyed != null && started != null) {
            // The row's own first sighting is preserved, so a poll does not keep
            // moving it to now. A different serial has no row yet and takes now.
            val firstSeen = storedRow
                ?.takeIf { it.serial == keyed }
                ?.firstSeenMillis
                ?: clock()
            runCatching {
                sensorDao.upsert(
                    SensorEntity(
                        serial = keyed,
                        startedAtMillis = started,
                        firstSeenMillis = firstSeen,
                        lifetimeDays = sensor.lifetimeDays,
                        productType = sensor.productType,
                    )
                )
            }
        }
        return sensor
    }

    /**
     * Recompute the delta against our own stored readings.
     *
     * LibreLinkUp's graph is ~15-minute aggregated, but we poll the current value
     * about once a minute and keep every sample, so after a few minutes of
     * running we can offer a proper ~5-minute delta where the API cannot.
     */
    private suspend fun refineDelta(result: SourceResult): GlucoseDelta? {
        val reading = result.snapshot.reading
        val window = dao.since(reading.timestampMillis - DELTA_LOOKBACK_MILLIS)
            .map { it.toReading() }
        return DeltaCalculator.compute(reading, window)
    }

    private suspend fun persist(result: SourceResult) {
        // The current reading is not always present in graphData, so add it
        // explicitly. REPLACE on the timestamp key makes the overlap harmless.
        val readings = result.history + result.snapshot.reading
        // Stamped once, here, with the moment of this fetch. The insert ignores
        // rows that already exist, so a reading keeps the arrival time of the poll
        // that first saw it rather than being restamped by every later window.
        val arrivedAt = clock()
        dao.insertAll(readings.map { ReadingEntity.from(it, arrivedAt) })
        // Blood tests are deliberately not pruned: a handful a day, and the only reference there is.
        dao.deleteBefore(clock() - HISTORY_RETENTION_MILLIS)

        // Refresh the summaries for the hours these readings touched. The writer
        // recomputes whole hours from raw rather than adding deltas, so the
        // repeated re-insertion of overlapping graph windows cannot double-count.
        rollups?.refreshFor(readings, result.sensor)
    }

    /**
     * Bring the rollup table in line with the readings table.
     *
     * Called once on startup. Cheap when they already agree, and the repair path
     * after the migration that introduced rollups, since that one creates the
     * table empty rather than trying to backfill inside a schema migration.
     */
    suspend fun ensureRollups() {
        val writer = rollups ?: return
        if (settings.rollupFormatVersionOnce() < ROLLUP_FORMAT_VERSION) {
            writer.rebuildAll(state.value.sensor)
            settings.saveRollupFormatVersion(ROLLUP_FORMAT_VERSION)
            return
        }
        writer.rebuildIfEmpty(state.value.sensor)
    }

    private fun sourceFor(credentials: LibreLinkUpCredentials): LibreLinkUpSource {
        val existing = source
        if (existing != null && sourceCredentials == credentials) return existing
        return LibreLinkUpSource(
            credentials = credentials,
            sessionStore = settings,
            httpClient = http,
            clock = clock,
        ).also {
            source = it
            sourceCredentials = credentials
        }
    }

    suspend fun signOut() {
        settings.clearCredentials()
        source = null
        sourceCredentials = null
        _state.value = CgmState(configured = false)
    }

    private companion object {
        /**
         * How long to wait before looking again when a pushed source has sent
         * nothing at all. Long, because there is nothing to retry: either xDrip+
         * is running or it is not, and asking sooner changes neither.
         */
        const val PUSH_IDLE_MILLIS = 60_000L

        /**
         * Two years. Issue #6 wants a one-year plot, and retention has to exceed
         * the longest window or the chart silently truncates. At roughly one
         * reading a minute that is ~1M rows, which SQLite handles fine because
         * every window is aggregated in SQL rather than loaded.
         */
        const val HISTORY_RETENTION_MILLIS = 730L * 24 * 60 * 60 * 1000

        private const val DAY_MILLIS = 24L * 60 * 60 * 1000

        /**
         * The shape of what the rollup table stores, bumped when that meaning
         * changes rather than when the schema does.
         *
         * Version 1: coverage buckets went from five minutes wide to fifteen.
         * Rows written under the old width counted up to twelve to the hour and
         * would be read against an expectation of four, so every hour of old
         * history would have read as fully covered. The table is derived from the
         * readings, which are kept for two years, so the answer is to build it
         * again rather than to try to convert it.
         */
        const val ROLLUP_FORMAT_VERSION = 1

        /** Only need enough context to find a reading ~5 minutes back. */
        const val DELTA_LOOKBACK_MILLIS = 30L * 60 * 1000
    }
}

/** Keeps the API's coarse delta when our own history has nothing better yet. */
private fun SourceResult.withRefinedDelta(refined: GlucoseDelta?): SourceResult =
    if (refined == null) this
    else copy(snapshot = snapshot.copy(delta = refined))

private fun SourceResult.withThresholds(thresholds: GlucoseThresholds): SourceResult =
    copy(snapshot = snapshot.copy(thresholds = thresholds))

private fun SourceResult.withUnit(unit: GlucoseUnit): SourceResult =
    copy(snapshot = snapshot.copy(unit = unit))

/**
 * Re-derive the effective thresholds from the account's values and [overrides].
 *
 * Always rebuilds from [CgmState.accountThresholds] rather than from whatever the
 * snapshot currently carries, because removing an override has to restore the
 * account's number — and only the account copy still knows it.
 */
private fun CgmState.withPreferencesApplied(
    overrides: ThresholdOverrides,
    unitOverride: GlucoseUnit?,
): CgmState {
    val accountUnit = accountUnit ?: snapshot?.unit
    val unit = unitOverride ?: accountUnit ?: GlucoseUnit.MGDL
    val account = accountThresholds ?: snapshot?.thresholds
    val thresholds = account?.let(overrides::applyTo)

    return copy(
        unit = unit,
        accountUnit = accountUnit,
        accountThresholds = account,
        snapshot = snapshot?.let { snap ->
            snap.copy(thresholds = thresholds ?: snap.thresholds, unit = unit)
        },
    )
}

private fun GlucoseSourceException.toErrorState(): ErrorState = when (this) {
    is GlucoseSourceException.AuthFailed ->
        ErrorState(R.string.err_sign_in_rejected, needsUser = true)
    is GlucoseSourceException.AccountActionRequired ->
        ErrorState(R.string.err_account_action, needsUser = true)
    is GlucoseSourceException.NoData ->
        ErrorState(R.string.err_no_reading, needsUser = false)
    is GlucoseSourceException.RateLimited ->
        ErrorState(R.string.err_rate_limited, needsUser = false)
    is GlucoseSourceException.Unreachable ->
        ErrorState(R.string.err_offline, needsUser = false)
    is GlucoseSourceException.Unexpected ->
        ErrorState(R.string.err_unexpected, needsUser = false)
}
