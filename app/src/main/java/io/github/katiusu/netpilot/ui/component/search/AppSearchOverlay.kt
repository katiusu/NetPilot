package io.github.katiusu.netpilot.ui.component.search

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.katiusu.netpilot.ui.component.appTopBarSafeInsets
import io.github.katiusu.netpilot.ui.util.pageStartInset
import top.yukonga.miuix.kmp.glass.GlassSearchOverlay
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.symbol.toImageVector

@Composable
fun AppSearchOverlay(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    blurEnabled: Boolean = true,
    scrollOffset: () -> Float = { 0f },
    searchTopPadding: () -> Dp = { 0.dp },
    content: @Composable ColumnScope.(String) -> Unit,
) {
    GlassSearchOverlay(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        label = label,
        modifier = modifier,
        blurEnabled = blurEnabled,
        // 与 miuix GlassSearchOverlayDefaults 保持一致：搜索 20dp、关闭用 Close1。
        searchIcon = MiuixIcons.Symbol.Search.toImageVector(defaultSize = 20.dp),
        closeIcon = MiuixIcons.Symbol.Close1.toImageVector(),
        scrollOffset = scrollOffset,
        searchTopPadding = searchTopPadding,
        topInsets = appTopBarSafeInsets(),
        horizontalInsetsModifier = Modifier.windowInsetsPadding(
            WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal),
        ).pageStartInset(),
        content = content,
    )
}
