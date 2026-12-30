package app.gridlink.ui.gridlink

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.gridlink.R
import app.gridlink.core.data.settings.SortOrder
import app.gridlink.ui.theme.GridlinkDimens
import app.gridlink.ui.theme.GridlinkRadii
import app.gridlink.ui.theme.GridlinkSpacing
import app.gridlink.ui.theme.GridlinkTheme
import app.gridlink.ui.theme.GridlinkType

/** One order the reader can pick: what the popup calls it, and the one word on the button. */
private enum class GridlinkSortChoice(
    val order: SortOrder,
    @StringRes val label: Int,
    @StringRes val short: Int,
    val icon: ImageVector,
) {
    NEWEST(
        SortOrder.DATE_DESC,
        R.string.gl_list_sort_newest,
        R.string.gl_list_sort_newest_short,
        Icons.Outlined.ArrowDownward,
    ),
    OLDEST(
        SortOrder.DATE_ASC,
        R.string.gl_list_sort_oldest,
        R.string.gl_list_sort_oldest_short,
        Icons.Outlined.ArrowUpward,
    ),
    SENDER(
        SortOrder.SENDER,
        R.string.gl_list_sort_sender,
        R.string.gl_list_sort_sender_short,
        Icons.Outlined.PersonOutline,
    ),
    STARRED(
        SortOrder.FLAGGED_FIRST,
        R.string.gl_list_sort_starred,
        R.string.gl_list_filter_starred,
        Icons.Outlined.StarOutline,
    ),
    UNREAD(
        SortOrder.UNREAD_FIRST,
        R.string.gl_list_sort_unread,
        R.string.gl_list_filter_unread,
        Icons.Outlined.MarkEmailUnread,
    ),
}

/**
 * The order the list is in, at the right of the filter row, and the popup that changes it.
 *
 * [bySender] is off in Sent and Drafts, where every sender is the reader and the order would only
 * put the whole folder under one name.
 */
@Composable
fun GridlinkSortButton(
    sort: SortOrder,
    onSort: (SortOrder) -> Unit,
    modifier: Modifier = Modifier,
    bySender: Boolean = true,
) {
    val colors = GridlinkTheme.colors
    var open by remember { mutableStateOf(false) }
    val current = GridlinkSortChoice.entries.firstOrNull { it.order == sort } ?: GridlinkSortChoice.NEWEST
    val spoken = stringResource(R.string.gl_list_sort_title) + ", " + stringResource(current.label)
    Row(
        modifier = modifier
            .height(GridlinkDimens.headerControl)
            .clip(RoundedCornerShape(GridlinkRadii.pill))
            .clickable(role = Role.Button) { open = true }
            .semantics { contentDescription = spoken }
            .padding(horizontal = GridlinkSpacing.s12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(GridlinkSpacing.s8),
    ) {
        Icon(
            imageVector = Icons.Outlined.SwapVert,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(SORT_ICON),
        )
        Text(text = stringResource(current.short), style = GridlinkType.metadata, color = colors.accent, maxLines = 1)
    }

    if (open) {
        GridlinkCenterSheet(onDismiss = { open = false }) {
            GridlinkSheetHeading(
                title = stringResource(R.string.gl_list_sort_title),
                icon = Icons.Outlined.SwapVert,
                subline = stringResource(R.string.gl_list_sort_hint),
            )
            GridlinkSheetDivider()
            GridlinkSortChoice.entries.filter { bySender || it != GridlinkSortChoice.SENDER }.forEach { choice ->
                val on = choice == current
                GridlinkSheetAction(
                    label = stringResource(choice.label),
                    icon = choice.icon,
                    tint = if (on) colors.accent else null,
                    onClick = {
                        open = false
                        if (!on) onSort(choice.order)
                    },
                    modifier = Modifier.semantics { selected = on },
                    trailing = if (on) {
                        {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(SORT_ICON),
                            )
                        }
                    } else {
                        null
                    },
                )
            }
            GridlinkSheetFooterSpace()
        }
    }
}

/** A list put in a new order starts from its top: the old place means nothing in the new order. */
@Composable
internal fun GridlinkTopOnSort(state: LazyListState, sort: SortOrder) {
    val shown = remember(state) { arrayOf(sort) }
    LaunchedEffect(state, sort) {
        if (shown[0] != sort) {
            shown[0] = sort
            state.scrollToItem(0)
        }
    }
}

/** The heading over one [GridlinkMailGroup], or nothing when it has none. */
@Composable
internal fun GridlinkGroupLabel(group: GridlinkMailGroup, gutter: androidx.compose.ui.unit.Dp = 0.dp) {
    when {
        group.title != null -> GridlinkSectionLabel(stringResource(group.title), gutter = gutter)
        group.name != null -> GridlinkSectionLabel(group.name, gutter = gutter, capitals = false)
    }
}

private val SORT_ICON = 18.dp
