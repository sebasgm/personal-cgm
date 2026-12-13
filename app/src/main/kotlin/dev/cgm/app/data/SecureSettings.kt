package dev.cgm.app.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.cgm.core.SensorInfo
import dev.cgm.core.AccessibilityPreferences
import dev.cgm.core.ReportPreferences
import dev.cgm.core.SourceKind
import dev.cgm.app.service.RelayConfig
import dev.cgm.core.AlarmKind
import dev.cgm.core.InsulinReminders
import dev.cgm.core.AlarmRuntimeState
import dev.cgm.core.AlarmSettings
import dev.cgm.core.FreshnessPolicy
import dev.cgm.core.GlucoseUnit
import dev.cgm.core.ThresholdOverrides
import dev.cgm.llu.LibreLinkUpCredentials
import dev.cgm.llu.LibreLinkUpSession
import dev.cgm.llu.SessionStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "cgm-settings")

/**
 * Credentials, session and preferences.
 *
 * Everything secret is stored as Keystore-encrypted ciphertext; DataStore only
 * ever sees an opaque Base64 string.
 */
class SecureSettings(private val context: Context) : SessionStore {

    private val json = Json { ignoreUnknownKeys = true }

    // -- credentials ------------------------------------------------------

    suspend fun saveCredentials(credentials: LibreLinkUpCredentials) {
        context.dataStore.edit {
            it[KEY_EMAIL] = credentials.email
            it[KEY_PASSWORD] = KeystoreCrypto.encrypt(credentials.password)
        }
    }

    suspend fun credentials(): LibreLinkUpCredentials? {
        val prefs = context.dataStore.data.first()
        val email = prefs[KEY_EMAIL] ?: return null
        val password = prefs[KEY_PASSWORD]?.let(KeystoreCrypto::decrypt) ?: return null
        return LibreLinkUpCredentials(email, password)
    }

    val isConfigured: Flow<Boolean> =
        context.dataStore.data.map { it[KEY_EMAIL] != null && it[KEY_PASSWORD] != null }

    suspend fun clearCredentials() {
        context.dataStore.edit {
            it.remove(KEY_EMAIL)
            it.remove(KEY_PASSWORD)
            it.remove(KEY_SESSION)
        }
    }

    // -- SessionStore -----------------------------------------------------

    override suspend fun load(): LibreLinkUpSession? {
        val blob = context.dataStore.data.first()[KEY_SESSION] ?: return null
        val plain = KeystoreCrypto.decrypt(blob) ?: return null
        return runCatching { json.decodeFromString<LibreLinkUpSession>(plain) }.getOrNull()
    }

    override suspend fun save(session: LibreLinkUpSession) {
        val blob = KeystoreCrypto.encrypt(json.encodeToString(session))
        context.dataStore.edit { it[KEY_SESSION] = blob }
    }

    override suspend fun clear() {
        context.dataStore.edit { it.remove(KEY_SESSION) }
    }

    // -- preferences ------------------------------------------------------

    val freshnessPolicy: Flow<FreshnessPolicy> = context.dataStore.data.map { prefs ->
        prefs[KEY_FRESHNESS]
            ?.let { runCatching { json.decodeFromString<FreshnessPolicy>(it) }.getOrNull() }
            ?: FreshnessPolicy.Default
    }

    suspend fun saveFreshnessPolicy(policy: FreshnessPolicy) {
        context.dataStore.edit { it[KEY_FRESHNESS] = json.encodeToString(policy) }
    }

    // -- ranges -----------------------------------------------------------

    /**
     * Boundaries the user has taken over from the account. Only the ones they
     * actually edited are stored, so the rest keep following LibreLinkUp.
     */
    val thresholdOverrides: Flow<ThresholdOverrides> = context.dataStore.data.map { prefs ->
        prefs[KEY_RANGES]
            ?.let { runCatching { json.decodeFromString<ThresholdOverrides>(it) }.getOrNull() }
            ?: ThresholdOverrides.None
    }

    suspend fun thresholdOverridesOnce(): ThresholdOverrides = thresholdOverrides.first()

    suspend fun saveThresholdOverrides(overrides: ThresholdOverrides) {
        context.dataStore.edit { it[KEY_RANGES] = json.encodeToString(overrides) }
    }

    /**
     * The unit the user chose, or null to keep following the account.
     *
     * Null is a real state rather than a default: LibreLinkUp reports which unit the
     * account is set to, and following it means someone who switches their official
     * app does not have to switch this one too. An unrecognised stored value falls
     * back to following the account rather than guessing.
     */
    val unitOverride: Flow<GlucoseUnit?> = context.dataStore.data.map { prefs ->
        prefs[KEY_UNIT]?.let { name -> runCatching { GlucoseUnit.valueOf(name) }.getOrNull() }
    }

    suspend fun unitOverrideOnce(): GlucoseUnit? = unitOverride.first()

    /**
     * Which version of the disclaimer has been accepted, or 0 for none.
     *
     * A version rather than a flag so that materially rewording it can ask again,
     * which a boolean could never do.
     */
    val disclaimerAcceptedVersion: Flow<Int> =
        context.dataStore.data.map { it[KEY_DISCLAIMER] ?: 0 }

    /**
     * The app's language as a BCP-47 tag, or null to follow the device.
     *
     * Null is meaningful rather than a default: Spanish is what `values/` holds, so
     * following the device still gives Spanish everywhere except an English phone.
     */
    val languageTag: Flow<String?> = context.dataStore.data.map { it[KEY_LANGUAGE] }

    suspend fun languageTagOnce(): String? = languageTag.first()

    suspend fun saveLanguageTag(tag: String?) {
        context.dataStore.edit {
            if (tag == null) it.remove(KEY_LANGUAGE) else it[KEY_LANGUAGE] = tag
        }
    }

    /**
     * When the periodic reminder was last shown, and whether it is switched off.
     *
     * Separate from the disclaimer's accepted version: that records a one-time
     * agreement, this is a recurring nudge. Turning the nudge off does not
     * withdraw the agreement, and the full notice stays in Settings either way.
     */
    val reminderLastShownMillis: Flow<Long> =
        context.dataStore.data.map { it[KEY_REMINDER_SHOWN] ?: 0L }

    val reminderSuppressed: Flow<Boolean> =
        context.dataStore.data.map { it[KEY_REMINDER_OFF] ?: false }

    suspend fun markReminderShown(atMillis: Long) {
        context.dataStore.edit { it[KEY_REMINDER_SHOWN] = atMillis }
    }

    suspend fun setReminderSuppressed(suppressed: Boolean) {
        context.dataStore.edit { it[KEY_REMINDER_OFF] = suppressed }
    }

    suspend fun acceptDisclaimer(version: Int) {
        context.dataStore.edit { it[KEY_DISCLAIMER] = version }
    }

    /**
     * Which shape of hourly rollup is in the database, or 0 for a table written
     * before anyone was counting.
     *
     * A number here rather than a Room migration because nothing about the schema
     * changes — the meaning of a column does, and a migration cannot recompute a
     * summary from readings it is not allowed to read mid-upgrade.
     */
    suspend fun rollupFormatVersionOnce(): Int =
        context.dataStore.data.map { it[KEY_ROLLUP_FORMAT] ?: 0 }.first()

    suspend fun saveRollupFormatVersion(version: Int) {
        context.dataStore.edit { it[KEY_ROLLUP_FORMAT] = version }
    }

    suspend fun saveUnitOverride(unit: GlucoseUnit?) {
        context.dataStore.edit {
            if (unit == null) it.remove(KEY_UNIT) else it[KEY_UNIT] = unit.name
        }
    }

    // -- relay ------------------------------------------------------------------

    /**
     * Where readings are pushed, and the key that authorises it.
     *
     * The key is encrypted like any other credential: it is the one thing
     * standing between a URL on the internet and someone's glucose.
     */
    val relayConfig: Flow<RelayConfig> = context.dataStore.data.map { prefs ->
        RelayConfig(
            baseUrl = prefs[KEY_RELAY_URL].orEmpty(),
            secret = prefs[KEY_RELAY_SECRET]?.let(KeystoreCrypto::decrypt).orEmpty(),
        )
    }

    suspend fun relayConfigOnce(): RelayConfig = relayConfig.first()

    suspend fun saveRelayConfig(config: RelayConfig) {
        context.dataStore.edit {
            it[KEY_RELAY_URL] = config.baseUrl.trim()
            it[KEY_RELAY_SECRET] = KeystoreCrypto.encrypt(config.secret)
        }
    }

    suspend fun clearRelay() {
        context.dataStore.edit {
            it.remove(KEY_RELAY_URL)
            it.remove(KEY_RELAY_SECRET)
        }
    }

    // -- insulin reminders -----------------------------------------------------

    /**
     * Standing reminders. Plain JSON: a handful of rows, no schema to migrate,
     * and nothing here is secret.
     */
    val reminders: Flow<InsulinReminders> = context.dataStore.data.map { prefs ->
        prefs[KEY_REMINDERS]
            ?.let { runCatching { json.decodeFromString<InsulinReminders>(it) }.getOrNull() }
            ?: InsulinReminders.Empty
    }

    suspend fun remindersOnce(): InsulinReminders = reminders.first()

    suspend fun saveReminders(value: InsulinReminders) {
        context.dataStore.edit { it[KEY_REMINDERS] = json.encodeToString(value) }
    }

    // -- accessibility --------------------------------------------------------

    /**
     * Font, text size, spacing and zone palette.
     *
     * Read before the first frame, because changing the typeface after the UI is
     * already drawn reflows everything — and someone who needs a larger face
     * should not have to watch the small one first.
     */
    val accessibility: Flow<AccessibilityPreferences> = context.dataStore.data.map { prefs ->
        prefs[KEY_ACCESSIBILITY]
            ?.let { runCatching { json.decodeFromString<AccessibilityPreferences>(it) }.getOrNull() }
            ?.sanitised()
            ?: AccessibilityPreferences.Default
    }

    suspend fun saveAccessibility(preferences: AccessibilityPreferences) {
        context.dataStore.edit {
            it[KEY_ACCESSIBILITY] = json.encodeToString(preferences.sanitised())
        }
    }

    // -- tour -----------------------------------------------------------------

    /**
     * Whether the guided tour has been finished or skipped.
     *
     * Stored so it is offered once rather than on every launch, and kept as a
     * boolean rather than a version: a tour is not something to re-run at people
     * because a feature was added. It stays reachable from Settings instead.
     */
    val tourSeen: Flow<Boolean> = context.dataStore.data.map { it[KEY_TOUR_SEEN] == true }

    suspend fun markTourSeen() {
        context.dataStore.edit { it[KEY_TOUR_SEEN] = true }
    }

    // -- source ---------------------------------------------------------------

    /** Which source readings come from. */
    val sourceKind: Flow<SourceKind> = context.dataStore.data.map { prefs ->
        SourceKind.ofId(prefs[KEY_SOURCE])
    }

    /**
     * Read without suspending, for the polling loop.
     *
     * The loop asks on every pass and cannot collect a Flow mid-iteration; a
     * blocking read of one string is cheaper than restructuring the loop around it.
     */
    suspend fun sourceKindOnce(): SourceKind = sourceKind.first()

    suspend fun setSourceKind(kind: SourceKind) {
        context.dataStore.edit { it[KEY_SOURCE] = kind.id }
    }

    // -- report ---------------------------------------------------------------

    /** Period, split and range count for the report shown on the Trends tab. */
    val reportPreferences: Flow<ReportPreferences> = context.dataStore.data.map { prefs ->
        prefs[KEY_REPORT]
            ?.let { runCatching { json.decodeFromString<ReportPreferences>(it) }.getOrNull() }
            ?.sanitised()
            ?: ReportPreferences.Default
    }

    suspend fun saveReportPreferences(preferences: ReportPreferences) {
        context.dataStore.edit {
            it[KEY_REPORT] = json.encodeToString(preferences.sanitised())
        }
    }

    // -- forecast -----------------------------------------------------------

    /**
     * Whether the chart draws a projection. Off by default: a guess about the
     * future has to be asked for, not arrive unannounced on a medical display.
     */
    val forecastEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[KEY_FORECAST] ?: false }

    suspend fun setForecastEnabled(enabled: Boolean) {
        context.dataStore.edit { it[KEY_FORECAST] = enabled }
    }

    /**
     * Whether an alarm is also announced on a connected car screen.
     *
     * Off by default, and that is not timidity. Turning it on posts the alarm a
     * second time shaped as a message, which is the only shape Android Auto
     * surfaces, and the car then reads it out loud — to whoever is in the car,
     * not only to the driver. A glucose reading spoken to passengers is a choice
     * someone makes, not a default they discover. See [CarAlertNotifier].
     */
    val carAlertsEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[KEY_CAR_ALERTS] ?: false }

    suspend fun setCarAlertsEnabled(enabled: Boolean) {
        context.dataStore.edit { it[KEY_CAR_ALERTS] = enabled }
    }

    suspend fun carAlertsEnabledOnce(): Boolean = carAlertsEnabled.first()

    // -- sensor -----------------------------------------------------------

    /**
     * How many days the sensor being worn is designed to last.
     *
     * Asked rather than detected. LibreLinkUp does send a product code, but no
     * public document maps it to a lifetime, and the app previously assumed 14
     * for everything — which reported "day 15/14" on a 15-day sensor and muted
     * it as expired a day early. The wearer knows which box it came out of; the
     * API does not reliably say.
     */
    val sensorLifetimeDays: Flow<Int> = context.dataStore.data.map {
        it[KEY_SENSOR_LIFETIME] ?: SensorInfo.DEFAULT_LIFETIME_DAYS
    }

    suspend fun setSensorLifetimeDays(days: Int) {
        context.dataStore.edit { it[KEY_SENSOR_LIFETIME] = days }
    }

    suspend fun sensorLifetimeDaysOnce(): Int = sensorLifetimeDays.first()

    // -- alarms -----------------------------------------------------------

    /**
     * Alarm configuration. Not secret, so stored as plain JSON — encrypting it
     * would only make it harder to inspect when an alarm misbehaves.
     */
    val alarmSettings: Flow<AlarmSettings> = context.dataStore.data.map { prefs ->
        prefs[KEY_ALARMS]
            ?.let { runCatching { json.decodeFromString<AlarmSettings>(it) }.getOrNull() }
            ?: AlarmSettings.Default
    }

    suspend fun alarmSettingsOnce(): AlarmSettings = alarmSettings.first()

    suspend fun saveAlarmSettings(settings: AlarmSettings) {
        context.dataStore.edit { it[KEY_ALARMS] = json.encodeToString(settings) }
    }

    /**
     * Alarm runtime state, persisted so that a restart does not re-announce an
     * alarm the user already heard and dismissed.
     */
    suspend fun alarmState(): AlarmRuntimeState {
        val raw = context.dataStore.data.first()[KEY_ALARM_STATE] ?: return AlarmRuntimeState.Empty
        return runCatching { json.decodeFromString<AlarmRuntimeState>(raw) }
            .getOrDefault(AlarmRuntimeState.Empty)
    }

    suspend fun saveAlarmState(state: AlarmRuntimeState) {
        context.dataStore.edit { it[KEY_ALARM_STATE] = json.encodeToString(state) }
    }

    suspend fun snoozeAlarm(kind: AlarmKind, forMillis: Long) {
        val snoozed = alarmState().snooze(kind, System.currentTimeMillis() + forMillis)
        saveAlarmState(snoozed)
    }

    /**
     * The meter the app reads, as its Bluetooth address, or null for none chosen.
     *
     * An address rather than a name: names are duplicated and editable, and the address
     * is what a connection is actually made to. The name is kept beside it only so a
     * screen can say which meter is chosen without asking Bluetooth for permission
     * first.
     *
     * Choosing one is the opt-in to automatic reading. There is no separate switch,
     * because a chosen meter that was never read would be a setting that does nothing.
     */
    val meterAddress: Flow<String?> = context.dataStore.data.map { it[KEY_METER_ADDRESS] }

    val meterName: Flow<String?> = context.dataStore.data.map { it[KEY_METER_NAME] }

    suspend fun saveMeter(address: String?, name: String?) {
        context.dataStore.edit {
            if (address == null) {
                it.remove(KEY_METER_ADDRESS)
                it.remove(KEY_METER_NAME)
            } else {
                it[KEY_METER_ADDRESS] = address
                if (name == null) it.remove(KEY_METER_NAME) else it[KEY_METER_NAME] = name
            }
        }
    }

    private companion object {
        val KEY_RELAY_URL: Preferences.Key<String> = stringPreferencesKey("relay_url")
        val KEY_RELAY_SECRET: Preferences.Key<String> = stringPreferencesKey("relay_secret_enc")
        val KEY_REMINDERS: Preferences.Key<String> = stringPreferencesKey("insulin_reminders")
        val KEY_ACCESSIBILITY: Preferences.Key<String> = stringPreferencesKey("accessibility")
        val KEY_REPORT: Preferences.Key<String> = stringPreferencesKey("report_preferences")
        val KEY_SOURCE: Preferences.Key<String> = stringPreferencesKey("source_kind")
        val KEY_METER_ADDRESS: Preferences.Key<String> = stringPreferencesKey("meter_address")
        val KEY_METER_NAME: Preferences.Key<String> = stringPreferencesKey("meter_name")
        val KEY_TOUR_SEEN: Preferences.Key<Boolean> = booleanPreferencesKey("tour_seen")
        val KEY_FORECAST: Preferences.Key<Boolean> = booleanPreferencesKey("forecast_enabled")
        val KEY_CAR_ALERTS: Preferences.Key<Boolean> = booleanPreferencesKey("car_alerts")
        val KEY_SENSOR_LIFETIME: Preferences.Key<Int> = intPreferencesKey("sensor_lifetime_days")
        val KEY_ALARMS: Preferences.Key<String> = stringPreferencesKey("alarm_settings")
        val KEY_ALARM_STATE: Preferences.Key<String> = stringPreferencesKey("alarm_state")
        val KEY_EMAIL: Preferences.Key<String> = stringPreferencesKey("llu_email")
        val KEY_PASSWORD: Preferences.Key<String> = stringPreferencesKey("llu_password_enc")
        val KEY_SESSION: Preferences.Key<String> = stringPreferencesKey("llu_session_enc")
        val KEY_FRESHNESS: Preferences.Key<String> = stringPreferencesKey("freshness_policy")
        val KEY_RANGES: Preferences.Key<String> = stringPreferencesKey("threshold_overrides")
        val KEY_UNIT: Preferences.Key<String> = stringPreferencesKey("display_unit")
        val KEY_DISCLAIMER: Preferences.Key<Int> = intPreferencesKey("disclaimer_version")
        val KEY_ROLLUP_FORMAT: Preferences.Key<Int> = intPreferencesKey("rollup_format_version")
        val KEY_REMINDER_SHOWN: Preferences.Key<Long> = longPreferencesKey("reminder_last_shown")
        val KEY_REMINDER_OFF: Preferences.Key<Boolean> = booleanPreferencesKey("reminder_off")
        val KEY_LANGUAGE: Preferences.Key<String> = stringPreferencesKey("language_tag")
    }
}
