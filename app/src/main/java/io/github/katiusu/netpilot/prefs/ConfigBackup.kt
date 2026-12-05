package io.github.katiusu.netpilot.prefs

import android.content.Context
import io.github.katiusu.netpilot.AppSettings
import io.github.katiusu.netpilot.core.datacard.DataCardRule
import io.github.katiusu.netpilot.core.datacard.DataCardStore
import io.github.katiusu.netpilot.core.datacard.SimPolicy
import io.github.katiusu.netpilot.core.datacard.SimReader
import io.github.katiusu.netpilot.core.datacard.SimSlotInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 统一配置导出 / 导入（JSON）。
 *
 * 之前的实现只遍历 [PrefsStore]（也就是 Miuix 偏好框架里那份
 * `miuix_template_prefs`），漏了外观设置（`app_settings`）和双卡策略 /
 * Wi-Fi 规则（`netpilot_datacard`）——结果是「导出成功、导入成功，但界面
 * 一点变化都没有」。现在按分区导出，导入时同时对旧版扁平格式做兼容。
 *
 * v2 结构：
 * ```json
 * {
 *   "_format": 2,
 *   "prefs":     { "<PrefsStore 键>": 值, ... },
 *   "app_settings": { "themeMode": "...", ... },
 *   "datacard":  { "home_sub_id": -1, "rules_enabled": true,
 *                  "policies": [...], "rules": [...] }
 * }
 * ```
 */
object ConfigBackup {

    private const val SKIP_PREFIX = "runtime_"
    private const val FORMAT_VERSION = 2

    private const val KEY_FORMAT = "_format"
    private const val SECTION_PREFS = "prefs"
    private const val SECTION_APP = "app_settings"
    private const val SECTION_DATACARD = "datacard"

    /** 导出全部可迁移配置。 */
    fun exportJson(context: Context): String {
        val root = JSONObject()
        root.put(KEY_FORMAT, FORMAT_VERSION)

        // 1) Miuix 偏好框架：选中项注册表 + 网络质量策略参数都在这份里。
        val prefs = JSONObject()
        PrefsStore.getAll().forEach { (key, value) ->
            if (key.startsWith(SKIP_PREFIX)) return@forEach
            prefs.put(key, toJsonValue(value))
        }
        root.put(SECTION_PREFS, prefs)

        // 2) 外观设置。以前漏掉，是「导入导出没反应」的原因之一。
        root.put(SECTION_APP, JSONObject(AppSettings.load(context).toJson()))

        // 3) 双卡策略与 Wi-Fi 规则。同样以前漏掉。
        val dataCard = JSONObject()
        // 没设过主卡时 homeSubId 是 -1 哨兵：导出时干脆不写这个键，而不是把哨兵当用户选择存下来。
        // 否则恢复端会把 -1 写回 prefs，从此「键不存在」分支再也走不到，升级迁移永久失效。
        val homeSubId = DataCardStore.homeSubId(context)
        if (homeSubId >= 0) dataCard.put("home_sub_id", homeSubId)
        dataCard.put("rules_enabled", DataCardStore.rulesEnabled(context))

        // 备份也要记下 ICCID：subId 在换卡 / 重插 / 部分机型重启后会变，
        // 只按 subId 恢复等于把策略套到别的卡上、或整条丢掉。ICCID 跟着 SIM 走，
        // 读不到（无权限 / eSIM 未就绪）就留空，导入端会回退 subId，旧行为不变。
        val iccidBySubId = SimReader.sims(context)
            .filter { it.iccid.isNotEmpty() }
            .associate { it.subId to it.iccid }

        val policies = JSONArray()
        DataCardStore.policies(context).values.forEach { p ->
            policies.put(
                JSONObject().apply {
                    put("subId", p.subId)
                    put("slotIndex", p.slotIndex)
                    iccidBySubId[p.subId]?.let { put("iccid", it) }
                    put("mode", p.mode.name)
                    put("enabled", p.enabled)
                    put("dataAllowed", p.dataAllowed)
                    put("downgradeModeValue", p.downgradeModeValue)
                    // 「自定义」模式下生效的两条子策略。漏掉的话，备份→恢复后
                    // 用户勾的自定义策略会悄悄退回默认值。
                    put("customNetworkQuality", p.customNetworkQuality)
                    put("customWifiDowngrade", p.customWifiDowngrade)
                }
            )
        }
        dataCard.put("policies", policies)

        val rules = JSONArray()
        DataCardStore.rules(context).forEach { r ->
            rules.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("name", r.name)
                    put("enabled", r.enabled)
                    put("ssid", r.ssid)
                    put("bssid", r.bssid)
                    put("targetSubId", r.targetSubId)
                    put("targetModeValue", r.targetModeValue)
                    put("priority", r.priority)
                    put("cooldownSec", r.cooldownSec)
                    put("revertOnLeave", r.revertOnLeave)
                }
            )
        }
        dataCard.put("rules", rules)
        root.put(SECTION_DATACARD, dataCard)

        return root.toString(2)
    }

    /** 导入配置；返回 false 表示 JSON 不合法或写入过程中抛异常。 */
    fun importJson(context: Context, json: String): Boolean {
        return try {
            val root = JSONObject(json)
            val isSectioned = root.has(SECTION_PREFS) ||
                root.has(SECTION_DATACARD) ||
                root.optInt(KEY_FORMAT, 0) >= 2

            if (!isSectioned) {
                // v1 兼容：整个 JSON 对象就是 PrefsStore 的一份扁平快照。
                applyPrefs(root)
            } else {
                root.optJSONObject(SECTION_PREFS)?.let { applyPrefs(it) }
                root.optJSONObject(SECTION_APP)?.let { section ->
                    AppSettings.save(context, AppSettings.fromJson(section.toString()))
                }
                root.optJSONObject(SECTION_DATACARD)?.let { applyDataCard(context, it) }
            }

            ConfigState.reload()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun applyPrefs(prefs: JSONObject) {
        prefs.keys().forEach { key ->
            val value: Any? = when (val raw = prefs.get(key)) {
                // getString 遇到数字/布尔元素会抛 JSONException，整份导入直接返回 false。
                // 备份可能来自旧版本或手工改过，这里按「跳过非字符串项」处理。
                is JSONArray -> (0 until raw.length())
                    .mapNotNull { i -> raw.optString(i).takeIf { it.isNotEmpty() } }
                    .toSet()
                JSONObject.NULL -> null
                else -> raw
            }
            PrefsStore.put(key, value)
        }
    }

    private fun applyDataCard(context: Context, section: JSONObject) {
        // -1 与缺键都表示「这份备份里没有主卡」：清掉本地键（而不是写 -1 进去），
        // 让 prefs 保持「没有这个键」的状态，下次读到会重新做一次一次性迁移。
        val restoredHome = section.optInt("home_sub_id", DataCardStore.HOME_SUB_UNSET)
        if (restoredHome >= 0) {
            DataCardStore.setHomeSubId(context, restoredHome)
        } else {
            DataCardStore.clearHomeSubId(context)
        }
        if (section.has("rules_enabled")) {
            DataCardStore.setRulesEnabled(context, section.optBoolean("rules_enabled", true))
        }

        section.optJSONArray("policies")?.let { arr ->
            // 先取当前卡列表：ICCID 对得上的条目要落到**现在这张卡**的 subId / 槽位上，
            // 因为备份里的 subId 是导出那台机器的编号，换卡后已经不可信。
            val sims: List<SimSlotInfo> = SimReader.sims(context)
            val list = ArrayList<SimPolicy>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val entry = BackupPolicyEntry(
                    subId = o.optInt("subId", -1),
                    slotIndex = o.optInt("slotIndex", 0),
                    iccid = o.optString("iccid", ""),
                    mode = o.optString("mode", ""),
                    enabled = o.optBoolean("enabled", true),
                    dataAllowed = o.optBoolean("dataAllowed", true),
                    downgradeModeValue = o.optInt("downgradeModeValue", 9),
                    customNetworkQuality = o.optBoolean("customNetworkQuality", true),
                    customWifiDowngrade = o.optBoolean("customWifiDowngrade", false),
                )
                // 映射逻辑挪进纯函数（BackupPolicyMap）：旧备份没有 iccid 时回退 subId，
                // 导入结果与 2.0.3 完全一致；映射本身有 JVM 单测覆盖。
                list += BackupPolicyMap.toSimPolicy(entry, sims)
            }
            // 空数组 = 清空，与下面 rules 的处理保持一致：用户导出后删掉全部策略再导入，
            // 意图就是「不要任何策略」；跳过空表会把旧策略留在机器上，与备份内容正好相反。
            DataCardStore.savePolicies(context, list)
        }

        section.optJSONArray("rules")?.let { arr ->
            val list = ArrayList<DataCardRule>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list += DataCardRule(
                    id = o.optString("id", "rule_$i"),
                    name = o.optString("name", ""),
                    enabled = o.optBoolean("enabled", true),
                    ssid = o.optString("ssid", ""),
                    bssid = o.optString("bssid", ""),
                    targetSubId = o.optInt("targetSubId", -1),
                    targetModeValue = o.optInt("targetModeValue", 0),
                    priority = o.optInt("priority", 0),
                    cooldownSec = o.optInt("cooldownSec", 120),
                    revertOnLeave = o.optBoolean("revertOnLeave", true),
                )
            }
            DataCardStore.saveRules(context, list)
        }
    }

    private fun toJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Set<*> -> JSONArray(value)
        else -> value
    }
}
