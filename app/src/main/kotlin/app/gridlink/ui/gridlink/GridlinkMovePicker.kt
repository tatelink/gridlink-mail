package app.gridlink.ui.gridlink

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gridlink.R
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkMotion
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType

/**
 * Where the selected messages are going: the account's own mailboxes, as a sheet.
 *
 * 🔴 It never picks a mailbox on the user's behalf. There is no preselected row and no confirm
 * button that would act on one. Move is the only action in the toolbar whose target is not implied
 * by its name, so the tap on the folder IS the confirmation, and the way to not move anything is to
 * dismiss. The recent folders are a shortcut to the same tap, never a default.
 *
 * ## Closed branches, and why they hide nothing
 * Until 2.1.17 every folder at every depth was listed open, because a branch you have to open is one
 * more thing between you and a folder you already know the name of. On an account with sixty folders
 * that made the one you wanted a long scroll away (support, 12-28-2026). So the tree starts closed,
 * the folders used last sit above it, and typing finds a folder wherever it is, closed branch or not.
 *
 * ## The card never changes height
 * Opening a branch or typing changes what is IN the list and never the size of the card, so Cancel
 * and the search box stay where the thumb left them.
 *
 * ## What is refused, and why it is shown refused rather than hidden
 * A folder that cannot receive these messages is drawn as an explanation ([GridlinkSheetAction] with
 * a null `onClick`, which is that component's own idiom for it) rather than dropped from the list:
 *
 *  - **[excludeId]**, the mailbox they are already in. Hiding it would leave a hole in a list the
 *    user reads as their folder tree, and "the Inbox is missing from this list" is a stranger
 *    thought than "the Inbox is greyed out because that is where they are".
 *  - **Drafts**, by role. The server would accept it; the result is somebody else's mail sitting in
 *    your drafts, marked as something you wrote and waiting to be finished — and the app would then
 *    offer to open it in the composer, which is the functional half of why this one is refused and
 *    the reason it is the only role that is. Sent is left enabled deliberately: filing a message
 *    there is only a claim about who sent it, which is the user's to make, and nothing in the app
 *    tries to resume a message from Sent. Junk and Trash stay enabled for the same reason, even
 *    though Delete and Spam reach them from the toolbar: they are real destinations for a real
 *    message, and a picker that quietly disagreed with the folder tree about which mailboxes exist
 *    would be lying about the account.
 */
@Composable
fun GridlinkMovePicker(
    tree: List<GridlinkFolder>,
    /** How many messages are moving, so the sheet can restate what it is about to act on. */
    count: Int,
    onDismiss: () -> Unit,
    onPick: (GridlinkFolder) -> Unit,
    modifier: Modifier = Modifier,
    /** The mailbox they are in now, drawn refused. Null when the caller cannot say. */
    excludeId: String? = null,
    /** The folders mail was last moved to, newest first. */
    recentIds: List<String> = emptyList(),
) {
    var typed by rememberSaveable { mutableStateOf("") }
    var open by remember { mutableStateOf(emptySet<String>()) }
    val query = typed.trim()
    val scroll = rememberScrollState()
    LaunchedEffect(query) { scroll.scrollTo(0) }

    GridlinkCenterSheet(onDismiss = onDismiss, modifier = modifier.height(PICKER_HEIGHT)) {
        GridlinkSheetHeading(
            title = pluralStringResource(R.plurals.gl_thread_move_messages, count, count),
            icon = Icons.Outlined.DriveFileMove,
            subline = stringResource(R.string.gl_thread_move_choose_folder),
        )
        GridlinkSheetDivider()
        GridlinkMoveSearch(typed = typed, onTyped = { typed = it })
        Column(modifier = Modifier.weight(1f).verticalScroll(scroll)) {
            when {
                tree.isEmpty() -> GridlinkSheetAction(
                    // Not an empty card. A mailbox with nowhere to move mail to is a real state, and
                    // silence there reads as the sheet having failed to load its own contents.
                    label = stringResource(R.string.gl_thread_move_no_folders),
                    icon = Icons.Outlined.DriveFileMove,
                    onClick = null,
                    subline = stringResource(R.string.gl_thread_move_no_folders_subline),
                )

                query.isEmpty() -> GridlinkMoveTree(
                    tree = tree,
                    recent = gridlinkMoveRecent(tree, recentIds, excludeId),
                    excludeId = excludeId,
                    open = open,
                    onToggle = { id -> open = if (id in open) open - id else open + id },
                    onPick = onPick,
                )

                else -> GridlinkMoveFound(
                    found = gridlinkMoveMatches(tree, query),
                    query = query,
                    excludeId = excludeId,
                    onPick = onPick,
                )
            }
        }
        GridlinkSheetDivider()
        // The only way out other than the scrim, and it is spelled out rather than left to a tap
        // outside: this sheet is the one place in the app where dismissing is a decision (nothing
        // has moved yet) rather than an acknowledgement.
        GridlinkTextButton(
            label = stringResource(R.string.inbox_cancel),
            onClick = onDismiss,
            modifier = Modifier
                .align(Alignment.End)
                .padding(end = GridlinkSpacing.s12),
        )
        GridlinkSheetFooterSpace()
    }
}

/** What the sheet lists before anything is typed: the last folders used, then the tree. */
@Composable
private fun GridlinkMoveTree(
    tree: List<GridlinkFolder>,
    recent: List<GridlinkMoveMatch>,
    excludeId: String?,
    open: Set<String>,
    onToggle: (String) -> Unit,
    onPick: (GridlinkFolder) -> Unit,
) {
    if (recent.isNotEmpty()) {
        GridlinkSectionLabel(stringResource(R.string.gl_thread_move_recent))
        recent.forEach { match ->
            GridlinkMoveRow(
                name = AnnotatedString(match.folder.name),
                icon = Icons.Outlined.Schedule,
                subline = match.path.ifEmpty { null },
                onClick = { onPick(match.folder) },
            )
        }
        GridlinkSectionLabel(stringResource(R.string.gl_thread_move_all))
    }
    gridlinkMoveTargets(tree, open).forEach { row ->
        key(row.folder.id) {
            val refused = gridlinkMoveRefusal(row.folder, excludeId)
            GridlinkMoveRow(
                name = AnnotatedString(row.folder.name),
                icon = row.folder.role.icon(),
                subline = refused,
                // Refused rows keep their seat and lose their tap. See this file's KDoc.
                onClick = if (refused == null) ({ onPick(row.folder) }) else null,
                depth = row.depth,
                branchOpen = if (row.folder.children.isEmpty()) null else row.folder.id in open,
                onToggle = { onToggle(row.folder.id) },
            )
        }
    }
}

/** Every folder whose name holds [query], wherever it sits, each saying where that is. */
@Composable
private fun GridlinkMoveFound(
    found: List<GridlinkMoveMatch>,
    query: String,
    excludeId: String?,
    onPick: (GridlinkFolder) -> Unit,
) {
    if (found.isEmpty()) {
        GridlinkSheetAction(
            label = stringResource(R.string.gl_thread_move_none_found),
            icon = Icons.Outlined.SearchOff,
            onClick = null,
        )
        return
    }
    GridlinkSectionLabel(pluralStringResource(R.plurals.gl_thread_move_found, found.size, found.size))
    val lit = SpanStyle(background = GridlinkTheme.colors.accent.copy(alpha = MATCH_FILL))
    found.forEach { match ->
        key(match.folder.id) {
            val refused = gridlinkMoveRefusal(match.folder, excludeId)
            val at = match.folder.name.indexOf(query, ignoreCase = true)
            GridlinkMoveRow(
                name = buildAnnotatedString {
                    append(match.folder.name.substring(0, at))
                    withStyle(lit) { append(match.folder.name.substring(at, at + query.length)) }
                    append(match.folder.name.substring(at + query.length))
                },
                icon = match.folder.role.icon(),
                subline = refused ?: match.path.ifEmpty { null },
                onClick = if (refused == null) ({ onPick(match.folder) }) else null,
            )
        }
    }
}

@Composable
private fun GridlinkMoveRow(
    name: AnnotatedString,
    icon: ImageVector,
    subline: String?,
    onClick: (() -> Unit)?,
    depth: Int = 0,
    /** Whether this folder's own folders are listed under it, or null when it has none. */
    branchOpen: Boolean? = null,
    onToggle: () -> Unit = {},
) {
    val colors = GridlinkTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = ROW_MIN_HEIGHT)
            .padding(start = GridlinkSpacing.chrome + GridlinkSpacing.folderIndentPerLevel * depth)
            .padding(end = GridlinkSpacing.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(ROW_ICON),
        )
        Column(Modifier.weight(1f).padding(horizontal = GridlinkSpacing.s16)) {
            Text(
                text = name,
                style = GridlinkType.senderName,
                color = if (onClick != null) colors.textPrimary else colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subline != null) {
                Text(
                    text = subline,
                    style = GridlinkType.metadata,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (branchOpen != null) {
            // Its own target, as in the folder tree: the row moves the mail, the arrow only looks.
            val turn by animateFloatAsState(
                targetValue = if (branchOpen) 0f else -90f,
                animationSpec = GridlinkMotion.standard(),
                label = "moveBranch",
            )
            Box(
                modifier = Modifier
                    .size(ARROW_TARGET)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onToggle),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = stringResource(
                        if (branchOpen) R.string.gl_thread_folder_collapse else R.string.gl_thread_folder_expand,
                    ) + " " + name.text,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(ROW_ICON).rotate(turn),
                )
            }
        }
    }
}

@Composable
private fun GridlinkMoveSearch(typed: String, onTyped: (String) -> Unit) {
    val colors = GridlinkTheme.colors
    val shape = RoundedCornerShape(GridlinkRadii.pill)
    Row(
        modifier = Modifier
            .padding(horizontal = GridlinkSpacing.s16)
            .padding(top = GridlinkSpacing.s12)
            .fillMaxWidth()
            .height(SEARCH_HEIGHT)
            .background(colors.surface, shape)
            .border(GridlinkDimens.hairline, colors.surfaceBorder, shape)
            .padding(start = GridlinkSpacing.s16, end = GridlinkSpacing.s8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Outlined.Search,
            contentDescription = null,
            tint = colors.textSecondary,
            modifier = Modifier.size(SEARCH_ICON),
        )
        BasicTextField(
            value = typed,
            onValueChange = onTyped,
            singleLine = true,
            textStyle = GridlinkType.senderName.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
            modifier = Modifier.weight(1f).padding(horizontal = GridlinkSpacing.s12),
            decorationBox = { field ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (typed.isEmpty()) {
                        Text(
                            text = stringResource(R.string.gl_thread_move_find),
                            style = GridlinkType.senderName,
                            color = colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                    field()
                }
            },
        )
        if (typed.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(ARROW_TARGET)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { onTyped("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.inbox_close_search),
                    tint = colors.textSecondary,
                    modifier = Modifier.size(SEARCH_ICON),
                )
            }
        }
    }
}

@Composable
private fun gridlinkMoveRefusal(folder: GridlinkFolder, excludeId: String?): String? = when {
    folder.id == excludeId -> stringResource(R.string.gl_thread_move_already_here)
    folder.role == GridlinkFolderRole.DRAFTS -> stringResource(R.string.gl_thread_move_drafts_refused)
    else -> null
}

/** The whole card, on a screen that has the room; a keyboard or a small phone makes it shorter. */
private val PICKER_HEIGHT: Dp = 600.dp
private val ROW_MIN_HEIGHT = 48.dp
private val ROW_ICON = 20.dp
private val ARROW_TARGET = 40.dp
private val SEARCH_HEIGHT = 44.dp
private val SEARCH_ICON = 18.dp
private const val MATCH_FILL = 0.28f
private const val RECENT_SHOWN = 3

/** A folder named out of its place in the tree, with [path] saying where that place is. */
data class GridlinkMoveMatch(val folder: GridlinkFolder, val path: String)

/** Every folder whose name holds [query], in tree order, inside closed branches included. */
fun gridlinkMoveMatches(
    folders: List<GridlinkFolder>,
    query: String,
    path: String = "",
): List<GridlinkMoveMatch> = folders.flatMap { folder ->
    val here = listOf(GridlinkMoveMatch(folder, path)).filter { folder.name.contains(query, ignoreCase = true) }
    here + gridlinkMoveMatches(folder.children, query, if (path.isEmpty()) folder.name else "$path / ${folder.name}")
}

/** [recentIds] as rows, without the ones that are gone from the account or could not take the mail. */
fun gridlinkMoveRecent(
    folders: List<GridlinkFolder>,
    recentIds: List<String>,
    excludeId: String?,
): List<GridlinkMoveMatch> {
    val all = gridlinkMoveMatches(folders, "").associateBy { it.folder.id }
    return recentIds.mapNotNull { all[it] }
        .filter { it.folder.id != excludeId && it.folder.role != GridlinkFolderRole.DRAFTS }
        .take(RECENT_SHOWN)
}

/** One destination row: the folder, and how deep in the tree it sits. */
data class GridlinkMoveTarget(val folder: GridlinkFolder, val depth: Int)

/**
 * The tree flattened, parents before children, every level included.
 *
 * ⚠️ Recurses through a refused folder rather than around it. Drafts and the source mailbox are
 * drawn refused but their children are ordinary user folders, and a subfolder of Inbox is a perfectly
 * good place to move mail to. Skipping the branch would silently remove real destinations because
 * their parent happened to be the one you were standing in.
 *
 * With [open], only the branches named in it are walked into; null walks into all of them.
 */
fun gridlinkMoveTargets(
    folders: List<GridlinkFolder>,
    open: Set<String>? = null,
    depth: Int = 0,
): List<GridlinkMoveTarget> = buildList {
    folders.forEach { folder ->
        add(GridlinkMoveTarget(folder, depth))
        if (open == null || folder.id in open) addAll(gridlinkMoveTargets(folder.children, open, depth + 1))
    }
}
