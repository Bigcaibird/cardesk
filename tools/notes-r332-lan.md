# 第三百三十二轮：局域网传输页闪屏（第 19 项 Phase 1：状态驱动渲染 + 抖动闸门）

构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`（BUILD SUCCESSFUL），
单测：`testSystemUnitTest --offline` 全量 **3224 条 / 0 失败 / 0 错误 / 0 跳过**（含本轮新增 10 条）。
**本轮未占模拟器**（Phase 1 边界：只做代码 + 单测 + 报告），实机复现判据见第七节，留给 Phase 2。
未 commit、未 push。

## 一、需求

用户：设置里的「局域网传输」页**一闪一闪**，伴随二维码 / 按钮上下跳，进页面和点「启动」时最明显。
要求先给第 1 阶段：定位根因、改代码、补单测、出报告；不启动模拟器。

诊断包：`/Users/roy/Documents/desktopapp/cardesk-logs-20261204-084032.zip`（解压到 `/tmp/fix-lan-flicker-1204/logs/`，不进仓库）。

## 二、日志证据

命中 `cardesk-20261204-1.txt`（其余分片无 LAN 记录）：

| 时刻 | 日志 | 含义 |
|---|---|---|
| 08:37:10.266 | `[EVT] 进入设置页 page=lan name=局域网传输` | 进页，`paint()` 第 1 次（未启动） |
| 08:37:10.319 | `自动热点：已排队准备 hotspot=false reason=热点未开，自动开启` | +53ms，`ensureHotspot()` 的 AUTO_ENABLING 分支第 2 次画 |
| 08:37:12.721 | `开启热点已下发（startSoftAp） trigger=局域网传输 verified=true stateAfter=12` | 350ms 防抖后才真正下发，其间 `onHint` 又画 |
| 08:37:12.879 | `[EVT] 启动局域网传输 dir=…/CarDesk` | 点击回调 `paint()`（服务还没起来，画面不变） |
| 08:37:15.037 | `局域网传输已启动 bind=0.0.0.0 port=18765 token=fffd*** …` | 服务绑定完成（点击后 2.16s） |
| 08:37:15.468 | `自动热点：局域网地址已就绪` | 第 1 次 `onReady` |
| 08:37:15.581 | `自动热点：热点已开且地址就绪，跳过开启 hotspot=true` | `onStarted` 里又调 `ensure()`，READY 分支再同步回调一次 `onReady` |
| 08:37:15.736 | `局域网传输启动回调成功 url=…` | `onStarted`：`paint()` + `ensureHotspot()` |
| 08:37:16.128 | `自动热点：局域网地址已就绪` | 第 2 次 `onReady`，同一状态再画一遍 |

日志由主线程与 `lan-auto-hotspot` 线程分别写入，同一秒内毫秒顺序可能交叉（如 15.229 排在 15.736 之后），不影响结论。

**同一就绪态被三条通路各应用一次**：后台任务末尾的 `onReady`、`onStarted` 里的 `paint()`、
`ensureHotspot()` 的 READY 分支（内部还会同步回调 `onReady`）。旧 `paint()` 里没有任何比较。

## 三、根因

旧 `SettingsOverlay.kt` 的 `pageLan()`（`git show HEAD:…` 共 201 行）一次「进页 + 点启动」的
`paint()` 调用点：

| # | 触发点 | 画面 |
|---|---|---|
| 1 | 页面尾部 `paint()`（L171） | 未启动 |
| 2 | `ensureHotspot()` AUTO_ENABLING 分支（L114） | 未启动 +「正在开启热点…」 |
| 3 | `onHint(ENABLING)`（L90） | **与 #2 相同** |
| 4 | `onHint(WAIT_IP)`（L90） | 等待地址提示 |
| 5 | 点击启动后的 `paint()`（L167） | 未启动（服务异步启动中）→ 多数时序下与 #4 相同 |
| 6 | 后台任务 `onReady`（L98） | 运行中 + 地址 + 二维码 |
| 7 | `onStarted` 内 `paint()`（L158） | **与 #6 相同** |
| 8 | `ensure()` READY 内同步 `onReady`（L98） | **与 #6 相同** |
| 9 | `ensureHotspot()` READY 分支（L122） | **与 #6 相同** |
| 10 | 第二次 `onReady`（L98） | **与 #6 相同** |

即近十次重绘、至少 5 帧与上一帧逐字节相同；就绪后 1.7 秒内连续 4 帧相同。

每次 `paint()` 的固定开销：

- 4 次无条件 `status / toggle / qr / qrHint .text =`（L58–82）—— `TextView.setText()` 无论内容变没变都会
  `requestLayout() + invalidate()`，一帧 4 次全屏 measure/layout/draw；
- `currentLanIp(context)` 枚举一次 `NetworkInterface`（L55），`url(context)` 内部 `resolveLanIp` **再枚举一次**（L57）；
- `rootDir()`（L51）内部 `mkdirs()` + `listFiles()`；
- 「刷新文件列表」走 `select(selectedKey)` 整页 `removeAllViews()` 重建。

车机上单次网卡枚举可达几十毫秒且全在主线程——这既是闪屏，也是可感知的卡顿。

## 四、修复

### 4.1 新增 `ui/LanTransferPageState.kt`（169 行，纯 JVM 可测）

```kotlin
data class LanTransferPageState(running, ipReady, address, hint, rootPath) {
    val showQr / statusText / toggleText / qrHintText   // 文案由状态派生（与旧 paint 逐字一致）
}
class LanTransferRenderGate(holdMs = FLAP_HOLD_MS) {
    val current / pendingState
    fun offer(next, nowMs): Boolean
    fun recheckInMs(nowMs): Long
    fun force(next, nowMs)
    fun reset()
    companion object { const val FLAP_HOLD_MS = 900L }
}
```

`offer()` 语义：

1. 首帧 → 接受；
2. 与已画状态相同 → 清 pending、拒绝；
3. **回到上一帧**且距上次落定 `< 900ms` → 视为抖动，记 `pendingState`、拒绝；
4. 其余 → 落定、接受。

即**前沿接受 + 回退抑制**：地址一就绪立刻上屏（不等窗口），刚出现就抖回去的那一下不画；
`recheckInMs()` 保证被压住的状态在窗口结束时重检落定，不会被永久吞掉。
900ms 比自动热点 `POLL_MS = 700ms` 略长，刚好盖住一次轮询抖动。

### 4.2 `ui/SettingsOverlay.kt`（`pageLan()` 自 6138 行起重写）

| 改动 | 位置 |
|---|---|
| `rootPath` 进页取一次，替代每帧 `rootDir()` | 6157 |
| `paintFiles()` 只重建 `listBox`，标题/说明/文件行挂到自己容器下 | 6190 |
| `snapshot()`：一次 `currentLanIp`，就绪后用 `url(ip)` 拼地址 | 6210 |
| `apply()`：逐控件先比 `text.toString()` 再 `setText`（双保险） | 6229 |
| `paint(force, logReady)`：闸门 → 拒绝则计数 + 限频日志 + 安排复检 | 6248 |
| `onReady` 只 `paint(logReady = true)`，重复回调被闸门挡掉、日志不刷屏 | 6284 |
| `ensureHotspot()` 先算提示、末尾只画一次首帧；`ensure` 抛错也仍有首帧 | 6306 |
| 启动 / 停止点击走 `paint(force = true)`（点击反馈不被去抖） | 6330 / 6349 |
| 「刷新文件列表」→ `paintFiles()`，不再整页重建 | 6370 |
| `pageTeardown` 移除 `renderHandler` 全部回调 | 6169 |

`ui/LanTransferServer.kt`：`url(context)` 改为 `url(resolveLanIp(context))`，新增 `fun url(host: String)`（L233 / L242），
一帧只枚举一次网卡。

### 4.3 为什么不是「加个 isDirty 标志」

单帧去重只省重复帧，救不了「就绪 → 未就绪 → 就绪」的抖动：一次轮询的 IP 闪回仍会让二维码整块消失再出现。
闸门用回退抑制专治这一类，并用「到点复检」保证真实变化 900ms 内一定落定；用户动作走 `force`，反馈不延迟。

## 五、单测（新增 10 条）

`app/src/test/java/com/cardesk/launcher/ui/LanTransferRenderGateTest.kt`（9 条，纯 JVM）：

| 用例 | 盯的行为 |
|---|---|
| 相同状态重复提交只重绘一次 | 0/100/200/900ms 仅首帧 |
| IP 未就绪到就绪只重绘一次_且立刻上屏 | 等待期 3 次不给帧；就绪帧不等窗口 |
| 就绪状态抖动在保持窗口内被去抖 | 700→1000 压住，1300 回就绪时清 pending |
| 抖动持续超过保持窗口后仍然落定 | `recheckInMs(1300) == 300`，1600 落定 |
| 没有待复检状态时不需要复检 | 正常页不排多余回调 |
| 用户直接操作可以强制落定 | `force` 跳过抑制 |
| 提示文案变化会重绘 | 真实状态变化不被误杀 |
| 就绪后状态行给出地址_未就绪时只画提示 | 文案派生 |
| 未运行时二维码不出现_并给出启动说明 | 文案派生 |

`app/src/test/java/com/cardesk/launcher/ui/LanTransferPageRefreshTest.kt`（1 条，Robolectric）：
真实渲染 `page=lan` 后连点 3 次「刷新文件列表」——状态行必须还是**同一个 View 实例**（没走 `select()` 整页重建），
「共享目录文件（N 个）」标题始终只有 1 份（没往 `hostCol` 追加行）。

## 六、验证

工具链（仓库未带 wrapper，本机路径）：

```bash
export JAVA_HOME=/Users/roy/Documents/desktopapp/toolchain/jdk-17.0.20.1+1/Contents/Home
export ANDROID_HOME=/Users/roy/Documents/desktopapp/toolchain/sdk
export ANDROID_SDK_ROOT=$ANDROID_HOME
export GRADLE_USER_HOME=/Users/roy/Documents/desktopapp/toolchain/gradle-home
G=/Users/roy/Documents/desktopapp/toolchain/gradle-8.7/bin/gradle
```

`JAVA_HOME` 必须带 `/Contents/Home`，否则报 `ERROR: JAVA_HOME is set to an invalid directory`（系统默认 JDK 11，AGP 8.5.2 需 17）。

| 项 | 结果 |
|---|---|
| `:app:compileSystemKotlin` | BUILD SUCCESSFUL（仅既有 warning） |
| `:app:testSystemUnitTest --tests "…LanTransferRenderGateTest"` | 9 / 0 / 0 / 0 |
| `:app:testSystemUnitTest --tests "…LanTransferPageRefreshTest"` | 1 / 0 / 0 / 0 |
| `:app:testSystemUnitTest` 全量 | **3224 / 0 失败 / 0 错误 / 0 跳过** |
| `:app:assembleSystem -PcardeskPackage=com.ecarx.cardesk`（与 test 同一次运行） | BUILD SUCCESSFUL 8m49s |
| 产物 | `app/build/outputs/apk/system/app-system.apk`，1,513,837 B，10:11 |
| `tools/check_no_external_mentions.sh` | exit 0（合规检查通过） |

改动面：`SettingsOverlay.kt` +132/−62、`LanTransferServer.kt` +12/−4，新增 3 个文件 442 行（状态/闸门 169、闸门单测 158、刷新回归 115）。

## 七、Phase 2：AVD 复现与判据（本轮未执行）

准备：AVD API 28/29 横屏 1920×1080；`adb install -r` 装 `app-system.apk`；
`adb shell screenrecord --time-limit 20 --bit-rate 8000000 /sdcard/lan.mp4`；
开发者选项开「显示布局边界」+「GPU 渲染模式分析」。

步骤：进 设置→局域网传输 停 10s（覆盖 350ms 防抖 + 轮询拿 IP）；点「启动」等二维码出现再停 5s；
停止→再启动 重复 2 次；电脑端断开/重连 Wi-Fi 制造 IP 抖动；连点「刷新文件列表」3 次。

判据（全部满足）：

- 录屏逐帧：二维码**只出现一次**，不出现「出现→消失→再出现」；状态行不闪回。
- `dumpsys gfxinfo <pkg> framestats`：进页 10s 内 janky 比例较修复前明显下降；`gfxinfo reset` 后点一次刷新，
  不出现整屏重绘条。
- logcat：`局域网页：状态未变，跳过重绘` 出现且 `skipped` 递增（限频 ≥2s 一条）；
  `自动热点：局域网地址已就绪` 一次启动流程只 1 条（旧实现 2 条）。
- 功能不回退：二维码可扫、上传/下载可用、停止后码消失、再启动能恢复。

## 八、风险与边界

| 风险 | 处理 |
|---|---|
| 闸门把真实变化误判成抖动 | 只抑制「回到上一帧」这一形态，900ms 后强制复检；提示文案变化走正常比较 |
| 900ms 不适配极慢车机 | 常量集中在 `FLAP_HOLD_MS`，可按实测调大；单测覆盖窗口边界 |
| `force` 绕过闸门 | 仅启动/停止两个用户动作使用，随后帧仍以其为比较基准 |

- 未改 `LanTransferAutoHotspot` 状态机：它本身行为正确（单飞 + 350ms 防抖 + 700ms 轮询），重复渲染是页面侧问题。
- 未在模拟器/真机运行，帧率收益只有静态走查 + 单测证据，实机数字留给 Phase 2。
- 回退：`git checkout -- app/src/main/java/com/cardesk/launcher/ui/{SettingsOverlay,LanTransferServer}.kt`
  并删两个新增源文件，无数据/协议变更。
