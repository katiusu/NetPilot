# NetPilot 2.0.4 Implementation Plan

> **For agentic workers:** 本计划由「洛白」为远编写，执行者按任务顺序做，任务内用 `- [ ]` 勾进度。**禁止本地编译 APK**；全部改动做完、静态分析通过后，**一次性** push 触发 GitHub Actions。禁止一步一推。

**Goal:** 修掉 2.0.3 遗留的「显示状态 ≠ 执行状态」缺陷（降级门控、主卡判定、开关三态），把 miuix 从 0.9.5-beta02 升到 0.9.5-rc04 并迁移到新的 Symbol 图标 / 主题体系，产出 2.0.4。

**Architecture:** 引入 `core/state/Effective.kt` 作为唯一的「生效状态」计算层；所有 UI、磁贴、服务、引擎只读它，写操作收口到唯一 setter。miuix 升级用「先扩依赖、再逐文件替换图标、最后删旧依赖」的顺序，保证每一步都可静态自检。

**Tech Stack:** Kotlin 2.4.20 / Compose BOM 2026.09.00 / miuix 0.9.5-rc04 / AGP 9.4.1 / Gradle 9.7.1 / minSdk 33, targetSdk 36, compileSdk 37.2。

**Spec:** 本文档 + `docs/RELEASE_NOTES_2.0.3.md`（上一版口径）+ 会话审计结论（见 `/root/.memory/projects/active/netpilot.md`）。

## Global Constraints

- 不本地跑 gradle / 不本地编译；只允许 `grep`、`python`、源码静态检查。
- 全部任务完成后**一次** push；push 前必须跑完 Phase 5 的静态门禁。
- 每个开关只有一个 effective 函数；**未配置 ≠ 关闭**；副作用只允许在唯一 setter 里发生。
- 新增行为改动必须带单元测试（`app/src/test`），CI 加 `:app:testDebugUnitTest`（AGP 9 不生成 release 变体单测任务）。
- 不新增第三方依赖（miuix 内部模块替换除外）。
- 版本号：versionCode 27 / versionName "2.0.4"。

## 已核实的 miuix 事实（2026-12-05 查证，勿再重复调研）

- 最新版：`0.9.5-rc04`（Maven Central 2026-12-03 发布），当前用 `0.9.5-beta02`。
- **rc03 破坏性变更**：删除 `miuix-icons`，`miuix-glass-icons` 由 `miuix-icons-symbol` 取代；旧模块最后版本停在 `0.9.5-rc02`。
- 新图标 API：`MiuixIcons.Symbol.X: VariableSymbol`；需要 `ImageVector` 的旧签名用 `symbol.toImageVector(weight = SymbolWeights.Light)`；Compose 直接用 `Symbol(symbol = ..., weight = ...)`。
- **rc04 破坏性变更**：`MiuixIcons.Symbol` 两个属性改名（`KeyboardMouseKeyboardMouseSharing→KeyboardMouseSharing`、`SusceptibleVerySusceptibleToCold→VerySusceptibleToCold`）——本仓库未使用，无影响。
- 主题包 diff（beta02→rc04）：仅 `MiuixTheme.kt` 变（`MiuixIndication` → `rememberMiuixIndication`，主题感知按压反馈）；`Colors.kt`/`TextStyles.kt`/`ThemeController.kt`/`ColorSchemeMode`（6 模式）**未变**。
- 本仓库共 **21 处** `MiuixIcons.*` 引用；其中 `MiuixIcons.Home`、`MiuixIcons.Close` 在 Symbol 中**无同名**：Home → `Symbol.HomeButton`（备选 `Symbol.MiHome`），Close → `Symbol.Close1/2/3`（需视觉选型）。
- `MiuixIcons.Glass.*`（14 处）全部移除：Glass.Search/More/ChevronForward/ChevronBackward/Back/Close → 对应 `Symbol.*`，箭头类用 `SymbolWeights.Light`。

## Decision Gate（开工前需远拍板，默认取 A）

- **D1 预测性返回**：A（默认）删除假开关与 `core/PredictiveBack.kt`，manifest 保持 `true`，文案改为说明「系统预测性返回已启用」；B 做成真动画（新增 `PredictiveBackHandler` 驱动的子页退场，工作量约 +2 天，推迟到 2.1）。理由：开关现状对系统零影响，留着就是假承诺。

## File Structure

| 文件 | 职责 |
|---|---|
| `core/state/Effective.kt`（新建） | 唯一生效状态计算：`monitor`（enabled/running/userStopped）、`cardPolicy(subId)`、`allowQualityDowngrade(subId)` |
| `core/NetPilot.kt` | 唯一写入口：`setAutoDowngrade` / `stopMonitor`（清 userStopped） |
| `core/datacard/DataCardStore.kt` | 持久化；新增 `policyOr(subId)` 供 Effective 使用，不再让调用方各自兜底 |
| `core/datacard/InactiveSimLte.kt` | 主卡判定改为按 slot/ICCID 解析，禁止 subId<=0 直接放行 |
| `ui/component/pref/HookCards.kt` | 开关回调不再直接 `ConfigState.set`，改走 NetPilot setter |
| `ui/theme/Theme.kt` | 保持 `MiuixTheme(controller=...)`；确认无旧 `MiuixIndication` 自绘 |
| `gradle/libs.versions.toml` | miuix → 0.9.5-rc04；`miuix-icons`/`miuix-glass-icons` → `miuix-icons-symbol` |
| `tools/check_miuix_imports.py`（新建） | push 前静态校验：每个 `top.yukonga.*` import 在 rc04 sources jar 中存在 |

## Phase 1 — 单一真源（P0/P1 核心）

### Task 1: Effective.kt + 契约测试
- [ ] 写 `app/src/test/java/.../EffectiveTest.kt`：未配置卡策略 → `allowQualityDowngrade=true`（默认策略）；`enabled=false` → false；`userStopped=true` → `monitor.enabled=false`；服务运行但 userStopped → 三态可区分
- [ ] 跑测试确认失败（函数不存在）
- [ ] 实现 `Effective.monitor(context)` / `Effective.cardPolicy(context, subId)` / `Effective.allowQualityDowngrade(context, subId)`
- [ ] 测试通过；commit

### Task 2: 降级门控改用 Effective
- [ ] 测试：`AutoDowngradeEngine` 在「无持久化策略」时不再跳过（注入 fake Effective）
- [ ] 改 `AutoDowngradeEngine.kt:141-156` 与 `NetPilot.kt:105-109` 走 `Effective.allowQualityDowngrade`，纳入 `SimPolicy.enabled`
- [ ] 测试通过；commit

### Task 3: 功能页开关走唯一 setter
- [ ] 测试：`HookCards` 的 spec 回调触发 `NetPilot.setAutoDowngrade`（用可观测 fake）
- [ ] 改 `FeaturesPage.kt:140` + `HookCards.kt:33-44`：新增 `onToggle` 参数，不再直接写 ConfigState
- [ ] 测试通过；commit

### Task 4: 三态对 UI 可见
- [ ] 测试：`MonitorService.ACTION_STOP` 后 `Effective.monitor` 三态为 stopped/running=false
- [ ] `DowngradeTileService.kt:73-84` 改读 Effective；磁贴加「已暂停」文案分支
- [ ] 测试通过；commit

### Task 5: 关闭开关即停循环
- [ ] 测试：`KEY_ENABLED=false` 时 `MonitorEngine.startLoop` 不进入 tick（在循环头复查 Effective）
- [ ] 改 `MonitorService.kt:82-84`、`:155` 与 `MonitorEngine` 循环头
- [ ] 测试通过；commit

## Phase 2 — 双卡与主卡

### Task 6: 主卡判定统一
- [ ] 测试：subId 失效（换卡后）时，仍能按 slot 找到主卡；不得锁两张卡
- [ ] 改 `InactiveSimLte.kt:56-75`（`primarySubId` 必须存在且匹配，否则按 slot 重解析）、`DataCardActivity.kt:86`、`DataCardEngine.kt:234-236` 统一调用同一函数
- [ ] 测试通过；commit

### Task 7: 备份带 ICCID
- [ ] 测试：导出→改 subId→导入，仍能还原到同卡
- [ ] 改 `ConfigBackup.kt:65-82/161-179`：`policies` 同时写 `iccid`，导入优先 ICCID、回退 subId
- [ ] 测试通过；commit

### Task 8: 不静默降级
- [ ] `FIXED_MODE` 迁移改为显式日志 + 保留原值；`RuleComponents.kt:44-54` 目标卡丢失时禁用规则并提示；`TaskerGate.kt:69-85` 不再吞异常
- [ ] 测试/手测路径记录；commit

## Phase 3 — miuix 0.9.5-rc04 升级与主题适配

### Task 9: 依赖切换
- [ ] `libs.versions.toml`：miuix=0.9.5-rc04；`miuix-icons`/`miuix-glass-icons` 换成 `miuix-icons-symbol-android`
- [ ] `app/build.gradle.kts` 同步依赖别名；`grep -rn miuix-icons\b|glass-icons` 确认零残留
- [ ] commit（不编译，编译留给 CI）

### Task 10: 图标迁移（21 处）
- [ ] `Glass.*` 14 处 → `Symbol.*`（箭头用 `SymbolWeights.Light`）；`Home` → `Symbol.HomeButton`；`Close` → 视觉选 `Close1/2/3`
- [ ] `imageVector =` 位置改 `MiuixIcons.Symbol.X.toImageVector(SymbolWeights.Light)`
- [ ] 全仓 `grep MiuixIcons\.` 复核：只剩 `MiuixIcons.Symbol.`
- [ ] commit

### Task 11: 主题与交互反馈
- [ ] 确认无自绘旧 `MiuixIndication`；`Theme.kt` 无需改（API 未变），只补注释
- [ ] 6 种主题模式（System/Light/Dark/Monet×3）在设置页、日志页、双卡页、关于页各扫一遍（真机）
- [ ] 记录截图/结论到 `docs/THEME_2.0.4.md`
- [ ] commit

## Phase 4 — 假开关清理（按 D1 结论）

### Task 12: 删除 PredictiveBack
- [ ] 删除 `core/PredictiveBack.kt`、`TemplateApp.onCreate` 调用、设置项 `predictive_back` 两条 strings（中/英/繁）
- [ ] changelog 注明「预测性返回由系统控制，移除无效开关」
- [ ] commit

## Phase 5 — 静态门禁（push 前必跑）

### Task 13: check_miuix_imports.py
- [ ] 下载 rc04 sources jar → 解包 → 校验每条 `top.yukonga.*` import 符号存在，输出 MISSING 列表并非零退出
- [ ] 本地跑：0 MISSING 才允许 push
- [ ] commit

### Task 14: 防回归守卫
- [ ] `tools/guard_state.sh`：非 `Effective.kt` 读 `MonitorSettings.KEY_*` → 报错；第二处写 `KEY_ENABLED` → 报错
- [ ] CI `build.yml` 加 `:app:testDebugUnitTest` 与两个脚本步骤
- [ ] commit

## Phase 6 — 发布

### Task 15: 版本与文档
- [ ] versionCode 27 / versionName 2.0.4；`assets/changelog.md` 追加；`docs/RELEASE_NOTES_2.0.4.md`
- [ ] 一次性 push → 等 CI → 校验 artifact entries ≥150、体积合理
- [ ] 建 tag `v2.0.4`（先 POST /git/refs 再建 release，省略 target_commitish）→ 上传 APK
- [ ] 真机验证：appops ignore 冷启动无崩、双卡页开关即时生效、a17 降级日志不再出现「未启用」

## Acceptance

- [ ] `:app:testDebugUnitTest` 全绿（新增 ≥12 条用例）
- [ ] 静态门禁 0 MISSING；两条 grep 守卫通过
- [ ] CI artifact 可安装，2.0.4 冷启动无崩溃
- [ ] 双卡页打开降级 → 引擎日志不再打印「未启用」；关开关 → 磁贴显示已停止
- [ ] 主题 6 模式目视无回归

## Risks

- rc03 图标迁移是本版最大不稳定源：用 `toImageVector` 保兼容，若 `VariableSymbol` 在某处不兼容则回退该处到 `Material Icons`（已有依赖），不许为此降级整个 miuix。
- 无本地编译，编译错误只能靠 CI 一次暴露：Task 9-11 完成后先做 import 级静态校验再 push。
- 主题感知反馈属库内行为，若真机观感异常，回退到 rc02 只升图标以外部分（保留 2.0.4 修复项）。
