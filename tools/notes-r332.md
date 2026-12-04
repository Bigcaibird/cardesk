# 第三百三十二轮：媒体键接管（旋钮首按不再拉起音乐 / 旋钮能暂停）

> 对应 Item：BUG-20261203-02（没在放歌时按一下旋钮 ⇒ 拉起音乐 App）、
> BUG-20261203-03（放歌时按旋钮 ⇒ 不能暂停 / 不能恢复）。
> 分支：`Bigcaibird/fix-media-keys-r2`（基于 `e766ab1`）。
> 前置：第三百一十五轮已把「按键增强」改走车机方控广播（`tools/notes-r315.md`），
> 但媒体键仍只在 `dispatchKeyEvent` 与 OEM 有序广播两条路上被看到。

## 一、根因：不是「策略不对」，是**按键根本没到我们手里**

真车的媒体键（旋钮按下 / 方向盘播放暂停）是标准 `KEYCODE_MEDIA_PLAY_PAUSE(85)`，
由系统 `MediaSessionService` **按「媒体键目标会话」直接路由**，默认不经过窗口的
`dispatchKeyEvent`。cardesk 以前不是 MediaSession 的持有者，于是：

1. **没有会话时**：系统把 85 回退给「最后一个媒体键接收者」—— 音乐 App 的
   `MediaButtonReceiver`，**按下即拉起**（BUG-02）；
2. **放歌时**：85 被音乐 App 自己的会话接走，或者当前会话不处理媒体键、
   系统又没有一个「我们的」目标 —— **桌面既收不到，也无法让它暂停**（BUG-03）；
3. 旧实现里那点「没有会话就返回 false 放行」的逻辑，只在窗口有焦点时成立，
   对真车这条路由无效；而一旦放行，系统照样回退到音乐 App。

结论：必须在**桌面可见期间成为媒体键目标**，才能同时做到「接住」和「不拉起」。

## 二、做法：前台持有 active MediaSession，按键先过一层路由

### 2.1 生命周期（`MediaKeyRuntime`）

- `MainActivity.onStart` → `onVisible(this)`：创建 / 复用 `MediaSession("CarDeskMediaKey")`，
  `addFlags(FLAG_HANDLES_MEDIA_BUTTONS)`，`isActive = true`，并
  `setMediaButtonReceiver(PendingIntent → OemKeyReceiver)` 作兜底。
  > `PendingIntent` **不能**加 `FLAG_IMMUTABLE`（targetSdk 29，系统要 `fillIn`
  > 一条带 `EXTRA_KEY_EVENT` 的 Intent）。
- `onStop` → `onHidden(this)`：`isActive = false`、摘掉 receiver、清配对状态。
  **后台绝不抢键** —— 用户在导航 / 音乐里按键仍归它们。
- `onDestroy` → `onDestroy(this)`：`release()`，只处理「当前 owner」的调用，
  避免 Activity 重建时旧实例把新实例刚激活的会话关掉。
- 自检：`Diagnostics` 新增「媒体键接管（第332轮）」段，读 `MediaKeyRuntime.snapshot()`
  （`mediaKey.visible / active / hasSession / received / handled / consumed /
  forwarded / dispatchOk / dispatchFail / lastKey / lastPath / lastDecision / lastReason`）。

### 2.2 决策（`MediaKeyRoute`，纯 Kotlin，JVM 单测钉边界）

| 条件 | 决策 | 说明 |
| --- | --- | --- |
| 不是 85/126/127 | PASS | 上一首 / 下一首 / 音量等不归这里 |
| 桌面不在前台 | PASS | 红线：不抢别的 App 的键 |
| 有可下发的目标 | HANDLE | 转给 `MusicController` → 真实会话 |
| 没有目标 | CONSUME | 吞掉，**绝不**调用会拉起播放器的入口 |
| 同一次按下的第二条路（600ms 内） | CONSUME | 去重，避免「按一下切两次」 |
| 已处理按下的抬起（1.5s 内） | CONSUME | 半对键不能再被系统解释一次 |
| 广播只发抬起（部分车机） | 当一次点击 | 兼容上一轮实车结论 |

两个窗口必须分开：**去重 600ms**（用户快速连按是两次独立意图）、
**配对抬起 1.5s**（长按可能超过 600ms，抬起仍要吞）。
第一版把两者都写成 1.5s，单测 `decide_sameKeyAfterDedupWindow_handlesAgain`
在 601ms 处抓到「第二下被吞」—— 已拆成 `isPaired(input, windowMs)`。

「有可下发的目标」不等于「有活动会话」：QQ 音乐车机版暂停后会**销毁会话**，
但广播样本还在（`MusicController.track.pkg == QqBroadcast.PACKAGE`）。
`MusicController.canDispatchWithoutSession()` 把这种情形也算作可下发，
否则暂停后再也按不响（这是第三百一十五轮之前就踩过的坑）。

### 2.3 三条来路 + 会话内其它键

- `Path.ACTIVITY`：`MainActivity.dispatchKeyEvent`（窗口有焦点时）；
- `Path.SESSION`：我们自己的 `MediaSession.Callback.onMediaButtonEvent`（真车主路）；
- `Path.BROADCAST`：清单 / 动态注册的 `OemKeyReceiver` 收到的 `ACTION_MEDIA_BUTTON`；
- **87/88/86/79/89/90**：我们成为顶层会话后这些键也会先到我们手里，必须
  `MediaController.dispatchMediaButtonEvent` **定向**还给真实会话；
  对方不收时（没声明 `FLAG_HANDLES_MEDIA_BUTTONS`）退化为 `transportControls`
  的 next / previous / stop。**只在按下做一次**，抬起也做会切两首。
  这里**不能**用 `AudioManager.dispatchMediaKeyEvent` —— 全局派发会再次路由到
  我们自己的会话，形成死循环。

### 2.4 自己发的全局键要让出目标（否则开机唤醒 / DMT 兜底会死循环）

`MusicSessionTracker.dispatchMediaKey()` 是现有代码里所有「补一条全局媒体键」的
唯一出口（开机唤醒、DMT 恢复与升级、暂停兜底、切歌兜底）。桌面在前台时它会把
键发回我们自己：

- 开机唤醒：键被自己接住 → 音乐叫不醒；
- DMT 的 play 升级（126 @ +400ms / +1000ms）：每升级一次就 toggle 一次 → 死循环。

改法：`MediaKeyRuntime.withSessionYielded { ... }` —— 先把 `isActive = false`，
执行完全局派发，500ms 后（仍可见且还是同一个会话）再激活；同时 2s 内从
`Path.SESSION` 回来的 126 记为「自己补发的回环」直接丢。
`dispatching` 再挡一层：下发过程中兜底路径再发键，不重复 toggle。

## 三、改动文件

| 文件 | 改动 |
| --- | --- |
| `core/media/MediaKeyRoute.kt` | **新增**：纯策略（三来路 / 两窗口 / PASS-HANDLE-CONSUME） |
| `core/media/MediaKeyRuntime.kt` | **新增**：会话生命周期、决策接线、87/88/86 定向转发、让出目标、诊断计数 |
| `core/media/MusicController.kt` | 新增 `canDispatchWithoutSession()`（QQ 广播样本仍在时仍可下发） |
| `core/media/MusicSessionTracker.kt` | 新增 `forwardMediaButton()`（含 transport 退化）；`dispatchMediaKey()` 包进 `withSessionYielded` |
| `MainActivity.kt` | 删掉 `handleMediaKey()` / `MEDIA_KEY_CONSUME_MS` / 两个消费字段；三处生命周期接 `MediaKeyRuntime` |
| `core/log/Diagnostics.kt` | 新增「媒体键接管（第332轮）」诊断段 |
| `test/.../MediaKeyRouteTest.kt` | **新增** 18 条：键码过滤、前台红线、两窗口边界、抬起/广播、长按重复、第三方通道 |

## 四、验证

- `MediaKeyRouteTest`：**18 / 18 通过**（含 601ms 边界回归）。
- `:app:testSystemUnitTest assembleSystem --offline`：**BUILD SUCCESSFUL**，
  全量 **3232 / 0 / 0**。
- 静态核对：`PendingIntent` 无 `FLAG_IMMUTABLE`；`onHidden` 先 `setMediaButtonReceiver(null)`
  再 `isActive=false`；所有入口都在主线程。
- **实车复测待做**（本轮环境限制见下）：判据是
  1）桌面前台、没有音乐会话，按旋钮 → 日志 `decision=CONSUME`，**不拉起**音乐；
  2）放歌中按旋钮 → `HANDLE` → `dispatchOk`，音乐暂停；再按 → 恢复；
  3）放歌中按方控下一首 → `forwarded` 增加，只切一首；
  4）桌面退到后台，按旋钮 → `PASS`，音乐 App 自己响应。

### 环境限制（为什么没在模拟器上做端到端）

`emulator-5572` 上同时有另一个 Orca worker（`fix-vc-reload-toast`）在跑 gradle，
同包名 `com.ecarx.cardesk` 的安装/启动会互相覆盖，本轮**不抢占**。
本机自有 AVD（`tools/emu28.sh`，端口 5560 / `cardesk28`）可复现，但真车路由
（`MediaSessionService` 的媒体键目标选择）与 OEM 注入方式才是这两个 bug 的现场，
模拟器只能验证「会话激活 / 决策日志」，不能替代实车判据。

## 五、风险与回退

- 最大风险：**顶层会话抢了别的 App 的媒体键**。已用 `onStart~onStop` 的可见性
  边界 + `PASS` 红线兜住；后台 `isActive=false` 且 receiver 摘除。
- 次要风险：87/88 转发两次（会话 + 窗口）。`handleKeyEvent` 对非 85/126/127
  只在 `Path.SESSION` 处理，窗口路径直接 `return false`。
- 回退：整轮改动集中在 3 个新文件 + 5 处接线；`git revert` 单个提交即可回到
  「只在窗口 / 广播处理」的第三百一十五轮行为。
