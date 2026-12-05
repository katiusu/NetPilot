package io.github.katiusu.netpilot

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import io.github.katiusu.netpilot.ui.screen.about.LicensePageContent
import io.github.katiusu.netpilot.ui.theme.AppTheme
import io.github.katiusu.netpilot.ui.util.applyWindowBackground
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

class LicenseActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        val language = LocaleHelper.getSavedLanguage(newBase)
        super.attachBaseContext(LocaleHelper.wrapContext(newBase, language))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val savedSettings = AppSettings.load(this)
        val themeMode = try {
            ColorSchemeMode.valueOf(savedSettings.themeMode)
        } catch (_: Exception) {
            ColorSchemeMode.System
        }
        val isBlurEnabled = savedSettings.isBlurEnabled

        applyWindowBackground(savedSettings.themeMode)

        setContent {
            AppTheme(themeMode = themeMode) {
                LicenseScreen(onBack = { finish() }, isBlurEnabled = isBlurEnabled)
            }
        }
    }
}

/**
 * 许可证页本体：Activity 与 NavDisplay 的 entry 都渲染它。
 *
 * 实际内容仍在 [LicensePageContent]（自带顶栏与返回箭头），这里只做入口收敛。
 */
@Composable
fun LicenseScreen(
    onBack: () -> Unit,
    isBlurEnabled: Boolean = true,
) {
    LicensePageContent(onBack = onBack, isBlurEnabled = isBlurEnabled)
}
