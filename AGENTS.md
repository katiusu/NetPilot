# AGENTS.md — NetPilot 工程约定

> 给未来的自己（和任何接手的 agent）看。这里的每一条都是踩过的坑，违反它就要重踩一遍。

## 1. 构建：只在 GitHub Actions 编译，禁止本地 gradle

- 本地不跑 `./gradlew`、不跑 `kotlinc`、不产出 APK。唯一的编译环境是 `.github/workflows/build.yml`。
- 一次改动**全部做完再推**：禁止「改一点 → push → 看 CI」的一步一推。推之前先做静态核对（见第 4 节）。
- CI 会依次跑：`tools/guard_state.sh` → `:app:testDebugUnitTest` → `:app:assembleRelease` → APK 结构校验。
- **AGP 9 不再生成 release 变体的单元测试任务**（`testReleaseUnitTest` 会报 task not found）；单测统一跑 `testDebugUnitTest`。
- 安装到真机：`pm install` 不能直接读 `/sdcard`（system_server 无 fuse 权限，avc denied），先 `cp` 到 `/data/local/tmp` 再 `pm install -r`。

## 2. 状态：一个开关只有一个「有效值」函数

- 所有「是否启用 / 是否允许」的判定都走 `core/state/Effective.kt`；不在 UI、磁贴、引擎里各读一份配置。
- **未配置 ≠ 已关闭**：没落盘过的卡策略按默认策略（默认允许网络质量降级）处理，不允许出现「界面显示开启、引擎判 null 跳过」。
- 写操作只留唯一 setter（如 `NetPilot.setAutoDowngrade`），UI 不得直接 `ConfigState.set` 业务开关。
- 新增行为必须带 JVM 单测（`app/src/test/...`，纯函数优先，不依赖 Android 框架）。
- `bash tools/guard_state.sh` 必须通过；它拦的就是上面三条的旁路。

## 3. miuix：用库里的实现，不自己写

- 图标只从 `top.yukonga.miuix.kmp.icon.symbol` 取（`miuix-icons-symbol` 模块），用 `Symbol(...)` 或 `VariableSymbol.toImageVector(weight)`；禁止自己画、禁止回退旧 `miuix-icons` / `miuix-glass-icons`（两者都止步 0.9.5-rc02）。
- 返回手势用 `top.yukonga.miuix.kmp.nav.*` 的 NavDisplay / PredictiveBackHandler，过渡用 `NavTransitions.MiuixDefault`；不要反射改 `ApplicationInfo`（历史上那个「预测性返回开关」就是无效的）。
- 主题/组件 API 以 rc04 sources 为准（`/tmp/miuix/all4`，必要时重新下载 sources jar 核对）。

## 4. 推送前的静态核对（无编译器时的最低门槛）

1. `bash tools/guard_state.sh` 通过。
2. 每个新增/修改的 Kotlin 文件：import 的符号在依赖里真实存在（miuix 的符号名逐个对 sources jar 的包目录/文件名核实，大小写敏感）。
3. `grep -rn "MiuixIcons\." app/src/main/java`：没有残留旧 `icon.extended` / `icon.glass` 引用。
4. 版本号三处一致：`app/build.gradle.kts` 的 versionCode/versionName、`changelog.md` 顶部条目、Release notes 文件名。
5. 改过 `Effective` 或卡策略 → 同步改/加测试。

## 5. 已知编译坑（踩过就记这里）

- **miuix 0.9.5-rc04 是 Kotlin 2.5.0 编的**；项目 Kotlin 版本必须 ≥ 2.5.0，否则 metadata 版本不兼容。升 miuix 必须同时核对 `kotlin-stdlib` 版本。
- **rc03 起 `miuix-icons` 被删**，改名为 `miuix-icons-symbol`（artifact: `miuix-icons-symbol-android`）；`Glass.*` 图标集不再提供，全部换 `Symbol.*`。`Home` 无同名符号（用 `HomeButton`），`Close` 用 `Close1/2/3`。
- **`miuix-nav` 依赖 `androidx.navigationevent:navigationevent-compose:1.2.0`**（传递依赖，不用手写版本），并且要求 `NavKey` 在持久化栈时 `@Serializable`；本工程用 `navBackStackOf` 内存栈，不引 serialization 插件。
- 主题包 rc03 起 `MiuixIndication(color=...)` 改为 `rememberMiuixIndication(onBackground, background)`。
- **miuix 0.9.5-rc04 的 AAR 是 JVM target 21 编的**：本模块 `compileOptions` 必须 `VERSION_21`。否则 compose 内联函数（`NavDisplay`/`entry`）报 `Cannot inline bytecode built with JVM target 21 into bytecode that is being built with JVM target 11`。AGP 9 内置 Kotlin 的 jvmTarget 由 `targetCompatibility` 推导，别另外配 `kotlinOptions`（KGP 没应用）。
- compileSdk 37.2 需要 `platforms;android-37.2`，CI 里已装；buildToolsVersion 固定 36.0.0。
