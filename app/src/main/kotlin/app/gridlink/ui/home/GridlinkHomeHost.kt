package app.gridlink.ui.home

import android.app.Application
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.gridlink.EmailOpenTarget
import app.gridlink.MailtoDraft
import app.gridlink.R
import app.gridlink.container
import app.gridlink.core.data.account.StoredAccount
import app.gridlink.core.data.settings.ThreadToolbarAction
import app.gridlink.core.data.settings.mergedInboxAccounts
import app.gridlink.push.PushController
import app.gridlink.ui.gridlink.GridlinkApp
import app.gridlink.ui.gridlink.GridlinkAttachment
import app.gridlink.ui.gridlink.GridlinkChromeConfig
import app.gridlink.ui.gridlink.GridlinkComposeDraft
import app.gridlink.ui.gridlink.GridlinkDestination
import app.gridlink.ui.gridlink.GridlinkEvent
import app.gridlink.ui.gridlink.GridlinkFileAttacher
import app.gridlink.ui.gridlink.GridlinkMenuAccount
import app.gridlink.ui.gridlink.GridlinkMenuItem
import app.gridlink.ui.gridlink.GridlinkOpenRequest
import app.gridlink.ui.gridlink.GridlinkOutboxSender
import app.gridlink.ui.gridlink.GridlinkRoot
import app.gridlink.ui.gridlink.GridlinkSampleContacts.GridlinkContact
import app.gridlink.ui.gridlink.GridlinkSyncAction
import app.gridlink.ui.gridlink.GridlinkSyncState
import app.gridlink.ui.gridlink.GridlinkUnifiedInbox
import app.gridlink.ui.gridlink.LocalGridlinkChrome
import app.gridlink.ui.gridlink.findActivity
import app.gridlink.ui.gridlink.gridlinkTypedRecipient
import app.gridlink.ui.gridlink.toGridlinkPalette
import app.gridlink.ui.gridlink.toModeOverride
import app.gridlink.ui.theme.GridlinkLook
import app.gridlink.ui.theme.gridlinkColorsFor
import app.gridlink.ui.theme.gridlinkModeAt
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The signed-in app: Gridlink's four tabs, over the account's real mail.
 *
 * ## What this file is for
 * The same job [app.gridlink.ui.connect.GridlinkSetupHost] does for the setup screen, one screen
 * later. [GridlinkRoot] renders values and reports gestures; [GridlinkMailViewModel] holds the
 * mailbox and performs the writes; this is the only place that knows both exist.
 *
 * ## 🔴 What is deliberately NOT sample data here
 * The menu's account address, the mailbox counts beside its rows and `initialLastSyncedAt` are all
 * stated below rather than left to [GridlinkApp]'s defaults. Those defaults used to BE the sample
 * identity, so forgetting one put `tate@gridlink.me` and "Synced 4 minutes ago" onto somebody
 * else's mailbox; they are empty and null now and the sample has to be asked for by name
 * ([gridlinkSampleChromeConfig]). The three are still passed explicitly here, because a host that
 * relies on an empty default is a host that says nothing about what it MEANT.
 *
 * ## Arriving from outside: `mailto:` links and notification taps
 * Both reach the activity as intents, are parsed there, and are handed down as payloads. This file
 * turns them into a [GridlinkOpenRequest], which is the one live channel [GridlinkRoot] takes for
 * "something outside asked for a screen". Two translations happen here and nowhere else:
 *
 * - **A `mailto:` becomes a draft.** `to`, `cc` and `bcc` each land on their own composer line
 *   (since 2.1.15; before that CC merged into TO and BCC was dropped because there was no blind
 *   line to put it on).
 * - **A notification names its mailbox**, and a message from a watched folder that is not the inbox
 *   needs that folder opened before it can be shown at all. See [GridlinkOpenRequest.Message].
 *
 * ⚠️ A share (`ACTION_SEND`) carrying files arrives as a subject and a body with the URIs stashed in
 * the container. The files are staged HERE, through [GridlinkFileAttacher], before the composer is
 * allowed to open: sharing a photo into this app produces a draft with the photo on it, which is
 * what "share to mail" has always meant everywhere else. The stash is cleared as it is read, so
 * nothing inherits it later and no expired read grant is retried.
 */
@Composable
fun GridlinkHomeHost(
    accountId: String,
    accounts: List<StoredAccount>,
    /** Hands off to upstream's settings, which is where identities, PGP and filters still live. */
    onOpenSettings: () -> Unit,
    /** Settings again, but landing on the tag manager: the tag picker's "Manage tags" row. */
    onManageTags: () -> Unit = onOpenSettings,
    /** Settings again, landing on the account list: the menu's Accounts row. */
    onOpenAccounts: () -> Unit = onOpenSettings,
    /** Makes another account current, from the drawer's address row. */
    onSwitchAccount: (String) -> Unit = {},
    /** A `mailto:` link or a share, parsed by the activity. Null when nothing is waiting. */
    pendingMailto: MailtoDraft? = null,
    onMailtoConsumed: () -> Unit = {},
    /**
     * The message a tapped notification wants open. 🔴 Already resolved to THIS account by the
     * caller: it withholds the payload until the switch it may need has happened, so anything
     * arriving here belongs to [accountId].
     */
    pendingEmailOpen: EmailOpenTarget? = null,
    onEmailOpenConsumed: () -> Unit = {},
    /**
     * A tab a widget tap wants to land on, or null. The agenda widget's rows send
     * [GridlinkDestination.CALENDAR] through here.
     */
    pendingSection: GridlinkDestination? = null,
    onSectionConsumed: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: GridlinkMailViewModel = viewModel(),
    davViewModel: GridlinkDavViewModel = viewModel(),
) {
    val application = LocalContext.current.applicationContext as Application
    val settings = application.container.settingsRepository
    // Before anything renders, so the first composition is already pointed at the right mailbox
    // rather than at a null one. Re-runs on an account switch; [GridlinkMailViewModel.bind] ignores
    // the repeats a configuration change causes.
    LaunchedEffect(accountId) {
        viewModel.bind(accountId)
        davViewModel.bind(accountId)
    }
    val mail by viewModel.mail.collectAsStateWithLifecycle()
    val folders by viewModel.folders.collectAsStateWithLifecycle()
    val scheduled by viewModel.scheduled.collectAsStateWithLifecycle()
    val snoozed by viewModel.snoozed.collectAsStateWithLifecycle()
    val menuCounts by viewModel.menuCounts.collectAsStateWithLifecycle()
    val merged by viewModel.mergedAccounts.collectAsStateWithLifecycle()
    val unifiedActive = merged.isNotEmpty()
    val leftOut by settings.mergedInboxExcluded.collectAsStateWithLifecycle(initialValue = emptySet())

    // 🔴 The push machinery's mirror of what the list is showing, and this is the only place that
    // knows. It decides which accounts a user-initiated arm may reseed silently, so a merged list
    // that failed to say so would announce mail the user is already looking at.
    //
    // Keyed on the account too, not only on the flag: [RootViewModel.switchAccount] deliberately
    // clears the mirror before it arms, and without the account in the key this effect would not
    // re-run to put it back, leaving a merged list mirrored as single. False during the arm is the
    // safe answer that switch wants; false forever afterwards is not.
    LaunchedEffect(accountId, merged) {
        PushController.mergedInboxVisible = merged
    }
    val calendar by davViewModel.calendar.collectAsStateWithLifecycle()
    val contacts by davViewModel.contacts.collectAsStateWithLifecycle()

    // 🔴 Initial value is null meaning "not read yet", NOT AUTO meaning "follows the sun". The two
    // are the same picture and a completely different fact, and the difference is the whole reason
    // this gate exists: see the wait below, and [GridlinkApp]'s `initialModeOverride`.
    val storedAppearance by settings.gridlinkAppearance.collectAsStateWithLifecycle(initialValue = null)

    // The open message's bottom bar, as configured in Settings. Read straight off the repository
    // rather than through the view model: nothing about it needs the account, and the initial value
    // is the shipped default, so the one frame before DataStore answers draws the bar it will keep
    // drawing for anyone who never changed it.
    val toolbarActions by settings.threadToolbarActions
        .collectAsStateWithLifecycle(initialValue = ThreadToolbarAction.DEFAULTS)

    val account = accounts.firstOrNull { it.id == accountId }

    // The address the menu sheet states. The username IS the address for every account this app can
    // create; `accountName` is the human label and is frequently empty, which would leave the one
    // line a user checks when mail stops arriving blank.
    val address = account?.username.orEmpty()
    val accountDisplay = account?.accountName?.trim()?.takeIf { it.isNotEmpty() } ?: address
    val launchSyncFlag = remember { AtomicBoolean(false) }

    // 🔴 Null on one account, which is what hides the drawer's pair, and null is also the honest
    // answer before any account has an inbox id: a merged list over accounts the app cannot query
    // yet would advertise a combined count it has no way to reach. Same "answerable account" test
    // [GridlinkMailViewModel.inboxWindow] uses.
    // Also null when the reader turned "Show All inboxes in the menu" off (Settings > Accounts):
    // the drawer then lists the account's own Inbox, exactly as it does with one account.
    val showAllInboxes by settings.showAllInboxes.collectAsStateWithLifecycle(initialValue = true)
    val unified = remember(accounts, unifiedActive, accountDisplay, showAllInboxes, leftOut) {
        val usable = accounts.filter { it.inboxId != null }
        if (usable.size < 2 || !showAllInboxes) {
            null
        } else {
            GridlinkUnifiedInbox(
                active = unifiedActive,
                // Summed off the accounts themselves, which is where the per-account unread already
                // lives. The folder tree beside this row belongs to ONE account and cannot answer it.
                unread = mergedInboxAccounts(usable.map { it.id }, leftOut).let { shown ->
                    usable.filter { it.id in shown }.sumOf { it.unread }
                },
                accountLabel = accountDisplay,
            )
        }
    }

    // 🔴 One attacher, and the sender is built AROUND it. It holds the staged file behind every
    // chip the composer is showing, so a second instance would leave the sender unable to find any
    // of them and refusing every attached send.
    val attacher = remember(application) {
        GridlinkFileAttacher(
            context = application,
            repository = application.container.mailRepository,
            accounts = application.container.accountStore,
        )
    }
    val sender = remember(application, attacher) {
        GridlinkOutboxSender(
            context = application,
            repository = application.container.mailRepository,
            accounts = application.container.accountStore,
            attacher = attacher,
        )
    }

    // Files shared into the app (ACTION_SEND), staged BEFORE the composer opens.
    //
    // 🔴 null means "not answered yet for this share", and the composer is held back until it is.
    // Attaching afterwards would mean opening a composer and then replacing its draft, and the
    // composer keys all of its state on the draft it was given: the replacement would reset the
    // fields, which for a share is exactly where the user has just started typing.
    //
    // The stash is cleared as it is read. A read grant behind a `content:` URI does not outlive the
    // share, so a second attempt later would fail anyway, and leaving it standing risks a much
    // later draft picking up a file from a share the user made this morning.
    var sharedFiles by remember(pendingMailto) { mutableStateOf<List<GridlinkAttachment>?>(null) }
    LaunchedEffect(pendingMailto) {
        if (pendingMailto == null) {
            sharedFiles = emptyList()
            return@LaunchedEffect
        }
        val uris = application.container.pendingShareUris
        application.container.pendingShareUris = emptyList()
        val staged = mutableListOf<GridlinkAttachment>()
        var failed = 0
        uris.forEach { uri ->
            runCatching { attacher.stage(uri) }
                .onSuccess { staged += it }
                .onFailure {
                    failed++
                    Log.w(TAG, "shared file could not be attached", it)
                }
        }
        // Said out loud rather than left to be noticed. A share that silently drops a file is the
        // user sending a message they believe carries a photo, which is the same class of failure
        // as the black hole the save flow just closed. The composer opens either way, with whatever
        // did attach, so the message is still there to fix.
        if (failed > 0) {
            Toast.makeText(
                application,
                if (failed == 1) {
                    application.getString(R.string.gl_vm_attach_failed)
                } else {
                    application.resources.getQuantityString(R.plurals.gl_vm_share_attach_failed, failed, failed)
                },
                Toast.LENGTH_LONG,
            ).show()
        }
        sharedFiles = staged
    }

    // The one-shot handed to [GridlinkRoot]. Remembered on the payloads themselves, so an unrelated
    // recomposition cannot mint a second request out of the same tap, and so the identity the
    // scaffold keys its effect on is stable until one of them actually changes.
    //
    // A notification outranks a `mailto:` when both are somehow waiting. Neither is lost: the
    // scaffold acknowledges one, that payload clears, and this recomputes to the other.
    val openRequest = remember(
        pendingEmailOpen, pendingMailto, pendingSection, sharedFiles, account?.inboxId, accounts, unifiedActive,
    ) {
        when {
            pendingEmailOpen != null -> {
                // The folder is named only when it is NOT the inbox. The inbox is the list the
                // scaffold is already holding, so passing it would spend a folder fetch to be told
                // what is on screen, and would leave the Folders tab parked on a mailbox nobody
                // opened. A notification for a watched folder DOES need it: see
                // [GridlinkOpenRequest.Message]. The key names the account in the unified inbox:
                // see [gridlinkNotificationOpen] for the wrong-account open that prevents.
                val owner = pendingEmailOpen.accountId?.let { id -> accounts.firstOrNull { it.id == id } }
                val (key, folder) = gridlinkNotificationOpen(
                    emailId = pendingEmailOpen.emailId,
                    accountId = owner?.id,
                    mailboxId = pendingEmailOpen.mailboxId,
                    ownerInboxId = (owner ?: account)?.inboxId,
                    unified = unifiedActive,
                )
                GridlinkOpenRequest.Message(id = key, folderId = folder)
            }
            pendingMailto != null -> {
                // Logged HERE and not inside the conversion, which stays a pure function so the
                // to/cc/bcc rule can be tested without a framework. Not the addresses themselves,
                // only that there were some: a log line is no place for a correspondent, and the
                // user is about to see the draft that is missing them.
                // Held back one recomposition while a share's files stage. See [sharedFiles].
                sharedFiles?.let {
                    GridlinkOpenRequest.Compose(
                        pendingMailto.toGridlinkDraft(application.getString(R.string.inbox_compose), it),
                    )
                }
            }
            // Last, and deliberately: the other two name a specific thing the user asked for, and a
            // request for a whole tab is the weakest claim on the screen of the three.
            pendingSection != null -> GridlinkOpenRequest.Section(pendingSection)
            else -> null
        }
    }

    // 🔴 Derived the same way [GridlinkDavViewModel.ownDomain] derives it, and the two MUST agree:
    // an event with no organiser is stamped with the view model's answer and the event card compares
    // it against this one. Empty is a working value, not a broken one; see that property.
    val ownDomain = address.substringAfter('@', "")

    // 🔴 Read through [rememberUpdatedState] rather than captured, because the config below is
    // remembered across recompositions: a directly captured lambda would go stale and the Settings
    // row would keep calling back into a composition that had moved on.
    val openSettings by rememberUpdatedState(onOpenSettings)
    val manageTags by rememberUpdatedState(onManageTags)
    val openAccounts by rememberUpdatedState(onOpenAccounts)
    val switchAccount by rememberUpdatedState(onSwitchAccount)
    // 🔴 Signed-in accounts only. An imported account with no credentials yet would break the inbox
    // it was switched into, which is why the settings list refuses the same switch.
    val otherAccounts = remember(accounts, accountId) {
        accounts
            .filter { it.id != accountId && application.container.accountStore.credentials(it.id) != null }
            .map { GridlinkMenuAccount(it.id, it.label(), it.username) }
    }
    // The composer's From line: the active account first, then every other signed-in account.
    val fromChoices = remember(accounts, accountId) {
        gridlinkFromChoices(accounts, accountId) { application.container.accountStore.credentials(it) != null }
    }
    // 🔴 menuCounts joins the remember keys: the config is rebuilt when a count changes or the
    // drawer keeps saying yesterday's number over today's Drafts.
    // 🔴 `unified` joins the remember keys for menuCounts' reason: the pair carries a live unread
    // sum and a live active flag, and a config held across a change would leave the drawer saying
    // yesterday's number, or worse, marking the wrong row as the one you are in.
    // The protocol the drawer's status line names. Its own key below: an IMAP account switched to
    // from a JMAP one must not keep the old protocol on the line.
    val protocol = account?.protocol?.name.orEmpty()
    val config = remember(
        accountDisplay, protocol, accounts.size, otherAccounts, menuCounts, unified, viewModel, davViewModel,
    ) {
        GridlinkChromeConfig(
            account = accountDisplay,
            protocol = protocol,
            accountCount = accounts.size,
            // Live numbers, from the folder table (Drafts) and the scheduled-send table. A zero is
            // omitted by the menu row itself (`takeIf { it > 0 }`), so an empty account still shows
            // an unnumbered row rather than a claimed-empty one.
            menuCounts = menuCounts,
            onSelectMenu = { item ->
                when (item) {
                    // Both rows land in upstream's settings screen, because that is still where
                    // accounts are managed, but they no longer land in the SAME PLACE. Settings
                    // opens the hub; Accounts opens the account list. They were one branch until
                    // 2026-08-23, and Tate read the result exactly as the duplicate it was:
                    // "menu, accounts just takes mw to settings page. remove? oe chsnge funxtion."
                    // A row that says "2 accounts" and then hands you the same page as the row
                    // above it has not earned its slot. Deep-linking is what makes it a different
                    // question rather than a differently-iconed copy of its neighbour.
                    GridlinkMenuItem.SETTINGS -> openSettings()
                    GridlinkMenuItem.ACCOUNTS -> openAccounts()
                    // Routed by the scaffold via [GridlinkChromeState.routeMenu], not from here:
                    // this config lives ABOVE the scaffold and cannot reach its navigation state.
                    GridlinkMenuItem.SCHEDULED, GridlinkMenuItem.SNOOZED, GridlinkMenuItem.DRAFTS -> Unit
                }
            },
            // 🔴 The boolean is the MAIL result and only the mail result. The calendar and address
            // book sync alongside it and report into the log, because a user who never turned them
            // on, or who signs in with OAuth (no password, so no Basic auth for DAV), would
            // otherwise sit under a permanent amber chip telling them their mail was broken.
            sync = GridlinkSyncAction {
                val userInitiated = !launchSyncFlag.getAndSet(false)
                val mailSynced = viewModel.sync(userInitiated = userInitiated)
                if (userInitiated || !viewModel.isManualDelivery(accountId)) {
                    davViewModel.sync()
                }
                mailSynced
            },
            // 🔴 On [appScope], not a composition scope. The palette pill sits in the menu sheet,
            // and the sheet closing is a plausible next frame; a write cancelled with the
            // composition would leave the pill lit and the preference unwritten, which is invisible
            // until the next cold launch. DataStore serialises its own writes, so a burst of taps
            // is safe.
            onSelectMode = { mode ->
                application.container.appScope.launch {
                    settings.setGridlinkPalette(mode.toGridlinkPalette())
                }
            },
            onSelectPreset = { preset ->
                application.container.appScope.launch { settings.setGridlinkPreset(preset) }
            },
            unifiedInbox = unified,
            // On the view model, not straight to DataStore like the palette above. The write is the
            // smaller half of this: the reader and the expanded threads have to be dropped in the
            // same breath, because the row keys the list hands out change shape across the switch.
            // See [GridlinkMailViewModel.setUnified].
            onSelectUnified = viewModel::setUnified,
            // On [appScope] for onSelectMode's reason. The list drops its merged state itself when
            // the setting goes off; see [GridlinkMailViewModel]'s init.
            onHideUnified = {
                application.container.appScope.launch { settings.setShowAllInboxes(false) }
            },
            otherAccounts = otherAccounts,
            onSwitchAccount = { switchAccount(it) },
        )
    }

    // ⚠️ Held back until DataStore answers, which is why this is not just an argument below.
    // [GridlinkApp]'s holder reads its seed exactly once, so composing it against a null we have not
    // finished reading pins the palette to the wrong value for the life of the process. The wait is
    // a disk read of a file the activity is already reading, so in practice one frame.
    //
    // Painted rather than left empty for that frame: an unpainted Box shows the window background,
    // which is upstream's light theme and would strobe white before an OLED launch. The colour is
    // the sun's answer because that is what an unpinned launch resolves to anyway, and a pinned one
    // is a fraction of a frame away from repainting.
    val appearance = storedAppearance
    if (appearance == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(gridlinkColorsFor(GridlinkLook(gridlinkModeAt(ZonedDateTime.now()))).background),
        )
        return
    }

    // The attachment whose save is waiting on the document picker, and the picker itself.
    //
    // ⚠️ Reached only below Android Q, where MediaStore's Downloads collection does not exist; on
    // everything since, a save never opens a picker at all. Kept rather than dropped because the
    // alternative on those releases is asking for WRITE_EXTERNAL_STORAGE.
    //
    // 🔴 Two halves because the contract only carries a filename out and a destination back: the
    // picker has no idea which attachment it is for, so the answer has to be parked here between
    // the tap and the result. Cleared on the way out either way — a cancelled picker returns null,
    // and holding the attachment past that would make the NEXT save write the wrong file.
    //
    // "*/*" and not the file's real type: the contract fixes its mime at construction, one launcher
    // ahead of knowing which file is coming. The suggested name carries the extension, which is
    // what actually decides how the saved file opens later.
    var pendingSave by remember { mutableStateOf<GridlinkAttachment?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { destination ->
        val attachment = pendingSave
        pendingSave = null
        if (destination != null && attachment != null) viewModel.saveAttachment(attachment, destination)
    }

    // The appointment whose attach is waiting on the document picker, parked here for [pendingSave]'s
    // reason: the contract carries a uri back and nothing else, so the event has to survive the trip.
    //
    // ⚠️ This picker IS shown on every release, unlike the save one above. Reading a file the user
    // has not chosen yet is not something an app gets to do quietly, and there is no equivalent of
    // "straight to Downloads" for an inbound file.
    var pendingAttach by remember { mutableStateOf<GridlinkEvent?>(null) }
    val attachLauncher = rememberLauncherForActivityResult(
        // OpenDocument rather than GetContent: it returns a uri that survives the trip through the
        // view model's IO dispatcher, which GetContent's does not promise to.
        ActivityResultContracts.OpenDocument(),
    ) { picked ->
        val event = pendingAttach
        pendingAttach = null
        if (picked != null && event != null) davViewModel.attachFile(event, picked)
    }

    // Leaving the app ends the offer to undo, so a held calendar delete goes out now rather than
    // being lost if the process is stopped in the background. Not for a rotation or a fold, which
    // also stop the activity but have the undo bar back a moment later.
    val activity = LocalContext.current.findActivity()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (activity?.isChangingConfigurations != true) davViewModel.commitEventDelete()
    }

    val manualAccount = remember(accountId, accounts) { viewModel.isManualDelivery(accountId) }
    GridlinkApp(
        initialModeOverride = appearance.palette.toModeOverride(),
        initialPreset = appearance.preset,
        initialSync = if (manualAccount) GridlinkSyncState.SYNCED else GridlinkSyncState.SYNCING,
        config = config,
        // Never synced in this process. See the note on the class.
        initialLastSyncedAt = null,
    ) {
        val chrome = LocalGridlinkChrome.current
        // One sync per account, at launch. Keyed on the account so switching fetches the new
        // mailbox, and NOT on anything that changes with a rotation, which would re-sync on every
        // hinge movement. Manual accounts skip automatic launch/switch sync while still syncing on
        // explicit pull-to-refresh.
        LaunchedEffect(accountId) {
            if (viewModel.shouldAutoSync()) {
                launchSyncFlag.set(true)
                try {
                    chrome.syncAllAccounts()
                } finally {
                    launchSyncFlag.set(false)
                }
            } else {
                viewModel.markPrimedWithoutAutoSync()
            }
        }
        GridlinkRoot(
            modifier = modifier,
            mail = mail,
            onMailAction = viewModel::act,
            undoDelete = viewModel.undoableDelete.collectAsStateWithLifecycle().value,
            onUndoDelete = viewModel::undoLastDelete,
            onUndoDeleteExpired = viewModel::forgetDelete,
            onOpenMail = viewModel::open,
            onSearchQuery = viewModel::search,
            onSearchOpenChange = viewModel::setSearchOpen,
            onToggleThread = viewModel::toggleThread,
            onFilter = viewModel::filter,
            onSortInbox = viewModel::sortInbox,
            onSortFolder = viewModel::sortFolder,
            onAllowImages = viewModel::setImagesAllowed,
            onSetTag = viewModel::setTag,
            onManageTags = manageTags,
            onLoadHeaders = viewModel::rawHeaders,
            onLoadReplyOriginal = viewModel::replyOriginal,
            fromChoices = fromChoices,
            onOpenAttachment = viewModel::openAttachment,
            // 🔴 No picker on anything modern. Android's document picker is another app's UI, in
            // another app's theme, and putting it in front of a one-tap save would be the only
            // white Material screen in this build. On Q and up the file goes straight to Downloads;
            // the picker survives only below Q, where the alternative is a permission prompt for
            // the whole of shared storage. See [GridlinkMailViewModel.saveAttachmentToDownloads].
            onSaveAttachment = { attachment ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    viewModel.saveAttachmentToDownloads(attachment)
                } else {
                    pendingSave = attachment
                    saveLauncher.launch(attachment.name)
                }
            },
            // The invitation card's three actions. All real here, unlike in the gallery: there is an
            // account to reply as, a phone to hand the event to, and bytes to fetch.
            onRespondToInvite = viewModel::respondToInvite,
            onAddToCalendar = viewModel::addInviteToCalendar,
            onOpenInvitation = viewModel::openInvitationFile,
            onSendReceipt = viewModel::sendReadReceipt,
            folders = folders,
            onFolderEdit = viewModel::editFolder,
            onMove = viewModel::move,
            onUnsubscribe = viewModel::unsubscribe,
            onOpenFolder = viewModel::openFolder,
            calendar = calendar,
            contacts = contacts,
            ownDomain = ownDomain,
            sender = sender,
            attacher = attacher,
            calendarWriter = davViewModel.calendarWriter,
            contactWriter = davViewModel.contactWriter,
            onOpenEventAttachment = davViewModel::openAttachment,
            eventAttachmentsSupported = davViewModel::attachmentsSupported,
            onAttachEventFile = { event ->
                pendingAttach = event
                // Everything, because a calendar attachment is whatever the organiser needs it to
                // be: a floor plan, a spreadsheet, a photo of a delivery note.
                attachLauncher.launch(arrayOf("*/*"))
            },
            onRemoveEventAttachment = davViewModel::removeAttachment,
            onDeleteEvent = davViewModel::deleteEvent,
            onRespondToEventInvite = davViewModel::respondToEventInvite,
            undoEventDelete = davViewModel.undoableEventDelete.collectAsStateWithLifecycle().value,
            onUndoEventDelete = davViewModel::undoEventDelete,
            onUndoEventDeleteExpired = davViewModel::commitEventDelete,
            scheduled = scheduled,
            onCancelScheduled = viewModel::cancelScheduled,
            snoozed = snoozed,
            onSnooze = viewModel::snooze,
            onWakeSnoozed = viewModel::wakeSnoozed,
            onEditDraft = viewModel::editDraft,
            onEmptyFolder = viewModel::emptyFolder,
            openRequest = openRequest,
            toolbarActions = toolbarActions,
            // Routed back to whichever payload built the request, so consuming one cannot cancel a
            // genuinely pending other. Reading `openRequest` rather than a captured flag keeps the
            // two halves impossible to get out of step.
            onOpenRequestConsumed = {
                when (openRequest) {
                    is GridlinkOpenRequest.Message -> onEmailOpenConsumed()
                    is GridlinkOpenRequest.Compose -> onMailtoConsumed()
                    is GridlinkOpenRequest.Section -> onSectionConsumed()
                    null -> Unit
                }
            },
        )
    }
}

/**
 * A parsed `mailto:` (or a share, which the activity parses into the same shape) as a draft the
 * composer can open, each address on the line the link named.
 */
internal fun MailtoDraft.toGridlinkDraft(
    /** The composer's heading, from resources (`R.string.inbox_compose`). */
    title: String,
    /** A share's files, already staged by [GridlinkFileAttacher]. Empty for a plain `mailto:`. */
    attachments: List<GridlinkAttachment> = emptyList(),
): GridlinkComposeDraft {
    val recipients = mailtoContacts(to)
    // Since 2.1.15 the composer has CC and BCC lines (support 12-28-2026), so each address lands on
    // the line the link named instead of CC merging into TO and BCC being dropped.
    val copied = mailtoContacts(cc).filterNot { c -> recipients.any { it.email.equals(c.email, true) } }
    val blind = mailtoContacts(bcc).filterNot { c ->
        (recipients + copied).any { it.email.equals(c.email, true) }
    }
    return GridlinkComposeDraft(
        title = title,
        recipients = recipients,
        cc = copied,
        bcc = blind,
        // Empty: a link-driven draft must not open with a half-typed search sitting under chips the
        // user did not type. Guarded by a test, because this was inherited from a seeded default
        // once and nothing failed.
        recipientQuery = "",
        subject = subject,
        body = body,
        quoted = null,
        // A share's files, staged before this draft was built. Empty for a `mailto:`, which
        // carries text and nothing else.
        attachments = attachments,
    )
}

/** One comma-separated mailto field as composer contacts, de-duplicated. */
private fun mailtoContacts(field: String): List<GridlinkContact> =
    field.split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }
        .map { candidate ->
            // The composer's own typed-address builder, so a linked recipient is indistinguishable
            // from one typed just now. The fallback is for addresses its validator would refuse
            // (odd but real ones exist): dropping them here would silently shrink the draft, and a
            // recipient the user cannot see is the one thing this conversion must never produce.
            gridlinkTypedRecipient(candidate) ?: GridlinkContact(
                id = "typed:${candidate.lowercase()}",
                given = "",
                family = candidate,
                role = "",
                email = candidate,
            )
        }

private const val TAG = "GridlinkHomeHost"
