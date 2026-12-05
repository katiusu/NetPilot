package io.github.katiusu.netpilot.ui.screen.about

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.katiusu.netpilot.AppSettings
import io.github.katiusu.netpilot.LicenseActivity
import io.github.katiusu.netpilot.ui.nav.AppRoute
import io.github.katiusu.netpilot.ui.nav.LocalAppNav
import io.github.katiusu.netpilot.ui.theme.AppTheme
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

class AboutActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val settings = remember { AppSettings.load(this) }
            val mode = remember(settings.themeMode) {
                runCatching { ColorSchemeMode.valueOf(settings.themeMode) }
                    .getOrDefault(ColorSchemeMode.System)
            }

            AppTheme(themeMode = mode) {
                AboutScreen(
                    onBack = { finish() },
                    isBlurEnabled = settings.isBlurEnabled,
                )
            }
        }
    }
}

/**
 * 关于页本体：Activity 与 NavDisplay 的 entry 都渲染它，避免两套实现。
 *
 * 返回按钮与内容原本直接写在 Activity 的 setContent 里；搬到这里之后，从应用内导航栈
 * 进来时同样有返回按钮（栈里没有 Activity 顶栏）。
 */
@Composable
fun AboutScreen(
    onBack: () -> Unit,
    isBlurEnabled: Boolean = true,
) {
    val context = LocalContext.current
    val appNav = LocalAppNav.current
    Box(modifier = Modifier.fillMaxSize()) {
        AboutPageContent(
            openLicensePage = {
                if (appNav != null) {
                    appNav.open(AppRoute.License)
                } else {
                    // 独立的 AboutActivity 里没有应用内栈，维持原来的外部跳转。
                    context.startActivity(Intent(context, LicenseActivity::class.java))
                }
            },
            isBlurEnabled = isBlurEnabled,
        )
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(start = 4.dp, top = 4.dp),
        ) {
            Icon(imageVector = MiuixIcons.Symbol.Back.toImageVector(), contentDescription = null)
        }
    }
}
