package io.github.katiusu.netpilot.ui.component.pref

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.katiusu.netpilot.R
import io.github.katiusu.netpilot.core.NetPilot
import io.github.katiusu.netpilot.core.monitor.MonitorSettings
import io.github.katiusu.netpilot.prefs.ConfigState
import io.github.katiusu.netpilot.prefs.OptionSpec
import io.github.katiusu.netpilot.bridge.HookStatusStore
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

@Composable
private fun optionSummary(spec: OptionSpec): String? {
    val base = spec.summaryRes.takeIf { it != 0 }?.let { stringResource(it) }
    if (!spec.showStatus) return base
    val applied = rememberHookApplied(spec.key)
    val status = stringResource(
        if (applied) R.string.hook_status_applied else R.string.hook_status_not_applied
    )
    return listOfNotNull(base, status).joinToString(" · ")
}

@Composable
fun HookSwitchCard(
    spec: OptionSpec,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val enabled = rememberOptionEnabled(spec)
    // 自动降级开关（KEY_ENABLED）读的是与写入同一个真源：读 ConfigState 直存的键会让
    // 「开关显示」脱离「起停服务 + 清 userStopped」这套副作用，重新变成两份状态。
    // 其余键仍是普通配置项，读法不变。
    val isAutoDowngrade = spec.key == MonitorSettings.KEY_ENABLED
    val checked = if (isAutoDowngrade) {
        NetPilot.autoDowngradeEnabled()
    } else {
        ConfigState.bool(spec.key, spec.defaultBoolean)
    }
    SwitchPreference(
        title = stringResource(spec.titleRes),
        summary = optionSummary(spec),
        checked = checked,
        onCheckedChange = { value ->
            if (isAutoDowngrade) {
                // 唯一入口：落配置 + 起停监控服务 + 清掉「用户停止」标记必须一起发生。
                // 只 ConfigState.set 会让界面显示已开启，而引擎仍记着「用户停过」不跑。
                NetPilot.setAutoDowngrade(context, value)
            } else {
                ConfigState.set(spec.key, value)
            }
            HookStatusStore.removeKeys(context, listOf(spec.key))
            if (value) {
                ensureScopeFor(spec)
                recordOptionApplied(context, spec)
            }
        },
        enabled = enabled,
        modifier = modifier,
    )
}

@Composable
fun HookCheckboxCard(
    spec: OptionSpec,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val enabled = rememberOptionEnabled(spec)
    val checked = ConfigState.bool(spec.key, spec.defaultBoolean)
    CheckboxPreference(
        title = stringResource(spec.titleRes),
        summary = optionSummary(spec),
        checked = checked,
        onCheckedChange = {
            ConfigState.set(spec.key, it)
            HookStatusStore.removeKeys(context, listOf(spec.key))
            if (it) {
                ensureScopeFor(spec)
                recordOptionApplied(context, spec)
            }
        },
        enabled = enabled,
        modifier = modifier,
    )
}

@Composable
fun HookArrowCard(
    spec: OptionSpec,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val enabled = rememberOptionEnabled(spec)
    ArrowPreference(
        title = stringResource(spec.titleRes),
        summary = spec.summaryRes.takeIf { it != 0 }?.let { stringResource(it) },
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
    )
}
