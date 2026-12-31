package app.gridlink.core.data.settings

import app.gridlink.core.data.account.StoredAccount
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A portable snapshot of the app's preferences — everything in the settings
 * [DataStore][SettingsRepository] plus the cross-cutting push scope and UI
 * language, and the account *configuration* (see [accounts]).
 *
 * Still excludes every credential: passwords and OAuth refresh tokens are sealed
 * with a device-bound AndroidKeyStore key, so they cannot be meaningfully moved to
 * another device. Imported accounts therefore arrive without a secret and stay
 * inert until the user signs in (enters the password in Accounts). Every field is
 * nullable so a backup written by an older or newer build still imports — unknown
 * keys are ignored and absent ones left as-is.
 */
@Serializable
data class SettingsBackup(
    val version: Int = 1,
    val widgetOpacity: Int? = null,
    val themeMode: String? = null,
    val dynamicColor: Boolean? = null,
    val listDensity: String? = null,
    val previewLines: String? = null,
    val swipeRight: String? = null,
    val swipeLeft: String? = null,
    val swipeLeftFar: String? = null,
    val sortOrder: String? = null,
    /** [SortOrder] names by [folderSortKey], for the lists that are not newest first. */
    val folderSorts: Map<String, String>? = null,
    /** Accounts left out of "All inboxes". */
    val mergedInboxExcluded: List<String>? = null,
    val contactSuggestions: Boolean? = null,
    val stripTracking: Boolean? = null,
    val confirmLinks: Boolean? = null,
    val blockRemoteImages: Boolean? = null,
    val imageAllowlist: List<String>? = null,
    val quietHoursEnabled: Boolean? = null,
    val quietHoursStart: Int? = null,
    val quietHoursEnd: Int? = null,
    val pushAllAccounts: Boolean? = null,
    /** App-locale language tag ("" = follow system). */
    val language: String? = null,
    val conversationView: Boolean? = null,
    /**
     * [ThreadToolbarAction] names the reader put on the open thread's bottom bar.
     *
     * A List because JSON has no set, and order carries no meaning here: the bar's order is the
     * enum's. An empty list is a real value (every switch off) and is why the field is nullable
     * rather than defaulting to the defaults — null means "this backup predates the setting".
     */
    val threadToolbarActions: List<String>? = null,
    val bundleAutomated: Boolean? = null,
    /** [MessageTextSize] name. */
    val messageTextSize: String? = null,
    val markReadOnOpen: Boolean? = null,
    val markReadOnDelete: Boolean? = null,
    val markReadOnArchive: Boolean? = null,
    val markReadOnMove: Boolean? = null,
    val unarchiveOnReply: Boolean? = null,
    val signatureOnReplies: Boolean? = null,
    val signatureBelowQuote: Boolean? = null,
    /** Whether the composer adds the standard "-- " delimiter line above the signature (#90). */
    val signatureDelimiter: Boolean? = null,
    /** [DeliveryMode] name (Instant / Battery saver). */
    val deliveryMode: String? = null,
    val notificationContent: String? = null,
    /**
     * The colour-coded tag definitions: keyword, label, colour.
     *
     * 🔴 The only place a tag's colour and display label are ever portable. The keyword itself
     * lives on the messages, on the server, so a restore onto a fresh install re-attaches the
     * colours to mail that already carries the tags. Without this the tags survive but arrive
     * unnamed and grey — see [MailTag].
     */
    val mailTags: List<MailTag>? = null,
    /**
     * Account configuration WITHOUT any secret: server, username, protocol, IMAP/SMTP
     * endpoints, identities, signature, colour, sync window, notification opt-out. The
     * password/refresh-token slot is never exported; [StoredAccount.oauthAccessToken] and
     * device/sync state (inbox id, unread) are cleared before export. See AccountStore.
     */
    val accounts: List<StoredAccount>? = null,
) {
    /**
     * True when this decoded to something that actually looks like a Gridlink backup — at least one
     * known field is present. An unrelated JSON file decodes (unknown keys ignored) to an all-null
     * instance; treat that as invalid rather than silently "importing nothing".
     */
    fun isPlausible(): Boolean =
        themeMode != null || dynamicColor != null || listDensity != null || previewLines != null ||
            swipeRight != null || swipeLeft != null || swipeLeftFar != null || sortOrder != null || contactSuggestions != null ||
            stripTracking != null || confirmLinks != null || imageAllowlist != null ||
            quietHoursEnabled != null || quietHoursStart != null || quietHoursEnd != null ||
            pushAllAccounts != null || language != null || conversationView != null ||
            messageTextSize != null || markReadOnOpen != null || markReadOnDelete != null ||
            accounts != null
}

/** JSON (de)serialization for [SettingsBackup] export/import files. */
object SettingsBackupCodec {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(backup: SettingsBackup): String =
        json.encodeToString(SettingsBackup.serializer(), backup)

    /** Parses a backup file; returns null if the text is not a valid backup. */
    fun decode(text: String): SettingsBackup? =
        runCatching { json.decodeFromString(SettingsBackup.serializer(), text) }.getOrNull()
}
