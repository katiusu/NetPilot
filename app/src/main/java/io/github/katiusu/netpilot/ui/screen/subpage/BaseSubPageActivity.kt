package io.github.katiusu.netpilot.ui.screen.subpage

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.katiusu.netpilot.AppSettings
import io.github.katiusu.netpilot.LocaleHelper
import io.github.katiusu.netpilot.ui.component.SubPageScaffold
import io.github.katiusu.netpilot.ui.theme.AppTheme
import io.github.katiusu.netpilot.ui.util.applyWindowBackground
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

/**
 * 子页 Activity 的公共壳。
 *
 * 这里只保留子页 Activity 自己需要的东西（主题模式、语言包装、窗口背景）；真正的界面
 * 内容由子类 [SubPageContent] 提供，子类只该保留 titleRes 与这一段内容。
 *
 * 从应用内导航栈进来时不会再走这个 Activity，而是由 NavDisplay 的 entry 调
 * [SubPageScaffoldContainer]；两者渲染的是同一棵组合树，所以不会出现两套实现。
 */
abstract class BaseSubPageActivity : ComponentActivity() {

    @get:StringRes
    protected abstract val titleRes: Int

    protected open val topBarActions: (@Composable () -> Unit)? = null

    @Composable
    protected abstract fun SubPageContent(
        isBlurEnabled: Boolean,
        contentPadding: PaddingValues,
    )

    // onCreate 里算一次，交给 SubPageContainer 用（与改造前读的是同一份设置）。
    private var themeMode: ColorSchemeMode = ColorSchemeMode.System
    private var isBlurEnabled: Boolean = true

    override fun attachBaseContext(newBase: Context) {
        val language = LocaleHelper.getSavedLanguage(newBase)
        super.attachBaseContext(LocaleHelper.wrapContext(newBase, language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val settings = AppSettings.load(this)
        themeMode = try {
            ColorSchemeMode.valueOf(settings.themeMode)
        } catch (_: Exception) {
            ColorSchemeMode.System
        }
        isBlurEnabled = settings.isBlurEnabled
        applyWindowBackground(settings.themeMode)

        setContent {
            SubPageContainer(onBack = { finish() }) { padding ->
                SubPageContent(isBlurEnabled, padding)
            }
        }
    }

    @Composable
    protected fun SubPageContainer(
        onBack: () -> Unit,
        content: @Composable (PaddingValues) -> Unit,
    ) {
        AppTheme(themeMode = themeMode) {
            SubPageScaffoldContainer(
                titleRes = titleRes,
                isBlurEnabled = isBlurEnabled,
                onBack = onBack,
                topBarActions = topBarActions,
                content = content,
            )
        }
    }
}

/**
 * 子页的外框（顶栏 + 返回 + 内容内边距），不含 AppTheme。
 *
 * 不含主题是有意的：Activity 外壳需要自己套 AppTheme（见 [BaseSubPageActivity.SubPageContainer]），
 * 而 NavDisplay 的 entry 已经在 MainActivity 的 AppTheme 里，再套一层只会多一次主题切换。
 */
@Composable
fun SubPageScaffoldContainer(
    @StringRes titleRes: Int,
    isBlurEnabled: Boolean,
    onBack: () -> Unit,
    topBarActions: (@Composable () -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    SubPageScaffold(
        title = stringResource(titleRes),
        isBlurEnabled = isBlurEnabled,
        onBack = onBack,
        topBarActions = topBarActions,
        content = content,
    )
}
