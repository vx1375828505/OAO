package com.ai.assistance.quro.ui.more

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.quro.R
import com.ai.assistance.quro.ui.settings.SettingsScaffold
import com.ai.assistance.quro.ui.theme.ChatColors

/**
 * [T-codex-host-mobile-ui] Independent card-based "More" storage page.
 *
 * Reached from the sidebar "More" entry directly below "Scheduled tasks".
 * Uses a ChatGPT-style 2-column equal-width rounded white grid layout
 * (title top-left, colorful clean icon bottom-left, clean whitespace).
 */
enum class MoreToolEntry {
    NOVEL_WRITING,
    RELATION_GRAPH,
}

object MoreToolsCatalog {
    val entries: List<MoreToolEntry> = listOf(
        MoreToolEntry.NOVEL_WRITING,
        MoreToolEntry.RELATION_GRAPH,
    )
}

@Composable
fun MoreToolsScreen(
    onBack: () -> Unit,
    onOpenNovelWriting: () -> Unit,
    onOpenRelationGraph: () -> Unit,
    pluginManager: com.ai.assistance.quro.plugin.PluginManager? = null,
    onOpenPlugin: (String) -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    SettingsScaffold(
        title = stringResource(R.string.more_tools_title),
        onBack = onBack,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.more_tools_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            MoreToolsCatalog.entries.chunked(2).forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    pair.forEach { entry ->
                        when (entry) {
                            MoreToolEntry.NOVEL_WRITING -> MoreToolGridCard(
                                icon = Icons.Outlined.Book,
                                iconTint = Color(0xFF4F46E5),
                                iconBadgeBg = Color(0xFFEEF2FF),
                                title = stringResource(R.string.more_tools_novel_writing_title),
                                onClick = onOpenNovelWriting,
                                modifier = Modifier.weight(1f),
                            )
                            MoreToolEntry.RELATION_GRAPH -> MoreToolGridCard(
                                icon = Icons.Outlined.GraphicEq,
                                iconTint = Color(0xFF0D9488),
                                iconBadgeBg = Color(0xFFF0FDFA),
                                title = stringResource(R.string.more_tools_relation_graph_title),
                                onClick = onOpenRelationGraph,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (pair.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }

            if (pluginManager != null) {
                com.ai.assistance.quro.ui.plugins.MoreToolsInstalledPluginsSection(
                    pluginManager = pluginManager,
                    onOpenPlugin = onOpenPlugin,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun MoreToolGridCard(
    icon: ImageVector,
    iconTint: Color,
    iconBadgeBg: Color,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = ChatColors.isDark
    val cardColor = if (isDark) scheme.surfaceContainerLow else Color.White
    val borderColor = if (isDark) scheme.outlineVariant.copy(alpha = 0.45f) else Color(0xFFE5E7EB)
    val badgeBg = if (isDark) iconTint.copy(alpha = 0.18f) else iconBadgeBg
    val shape = RoundedCornerShape(18.dp)

    Surface(
        modifier = modifier
            .height(124.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = cardColor,
        tonalElevation = 0.dp,
        shadowElevation = if (isDark) 0.dp else 1.dp,
        border = BorderStroke(0.5.dp, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.Start,
        ) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = iconTint,
                )
            }
        }
    }
}
