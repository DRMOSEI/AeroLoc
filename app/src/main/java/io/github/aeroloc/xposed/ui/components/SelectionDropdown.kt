package io.github.aeroloc.xposed.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Item as CouiItem
import com.itos.coui.menu.CouiMenuDefaults
import com.itos.coui.menu.CouiMenuItem
import com.itos.coui.menu.Menu as CouiMenu
import com.itos.coui.menu.couiMenuAnchor
import com.itos.coui.menu.rememberCouiMenuAnchor
import com.itos.coui.theme.CouiTheme

/**
 * Native ColorOS 17 selector row powered by COUI-Kit [CouiItem] + frosted glass [CouiMenu]
 * with native selection checkmark and touch-anchored spring animation.
 */
@Composable
fun <T> SelectionDropdown(
    title: String,
    options: List<T>,
    selected: T,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    contentPadding: PaddingValues? = null,
    clipRounded: Boolean = false
) {
    val isDark = CouiTheme.isDark
    val pageColors = CouiPageDefaults.themeColors()
    var expanded by remember { mutableStateOf(false) }
    val menuAnchor = rememberCouiMenuAnchor()

    val menuItems = remember(options, selected) {
        options.map { option ->
            CouiMenuItem(
                value = option,
                text = optionLabel(option),
                selected = option == selected
            )
        }
    }

    val itemModifier = if (clipRounded) {
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
    } else {
        Modifier.fillMaxWidth()
    }

    Box(modifier = modifier.couiMenuAnchor(menuAnchor)) {
        if (contentPadding != null) {
            CouiItem(
                modifier = itemModifier,
                title = {
                    Text(
                        text = title,
                        color = pageColors.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                summary = summary?.let { text ->
                    { Text(text = text, color = pageColors.summary) }
                },
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = optionLabel(selected),
                            style = MaterialTheme.typography.bodyMedium,
                            color = pageColors.summary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = Icons.Filled.UnfoldMore,
                            contentDescription = "展开选项",
                            modifier = Modifier.size(18.dp),
                            tint = pageColors.summary
                        )
                    }
                },
                onClick = { menuAnchor.open { expanded = true } },
                contentPadding = contentPadding
            )
        } else {
            CouiItem(
                modifier = itemModifier,
                title = {
                    Text(
                        text = title,
                        color = pageColors.title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                summary = summary?.let { text ->
                    { Text(text = text, color = pageColors.summary) }
                },
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = optionLabel(selected),
                            style = MaterialTheme.typography.bodyMedium,
                            color = pageColors.summary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            imageVector = Icons.Filled.UnfoldMore,
                            contentDescription = "展开选项",
                            modifier = Modifier.size(18.dp),
                            tint = pageColors.summary
                        )
                    }
                },
                onClick = { menuAnchor.open { expanded = true } }
            )
        }

        CouiMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            items = menuItems,
            onItemClick = { item ->
                expanded = false
                onSelect(item.value)
            },
            showSelectionCheckmark = true,
            style = CouiMenuDefaults.style(dark = isDark),
            anchor = menuAnchor
        )
    }
}
