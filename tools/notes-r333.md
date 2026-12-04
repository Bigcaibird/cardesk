# 第三百三十三轮：媒体键返工（快速连按算两次 / 无会话绝不拉起 / 暂停能恢复）

> 对应 Item：BUG-20261203-02（没在放歌时按旋钮 ⇒ 拉起音乐 App）、
> BUG-20261203-03（放歌时按旋钮 ⇒ 不能暂停 / 不能恢复）。
> 分支：`Bigcaibird/fix-media-keys-r2`（基于 `e766ab1`）。
> 前置：第三百三十二轮已把媒体键收进 `MediaKeyRuntime` / `MediaKeyRoute`
> （见 `tools/notes-r332.md`）。本轮返工的是那套策略里的三处**判据**。

## 一、根因：三条都是第三百三十二轮留下的判据错

第三百三十二轮把「按键接不接得住」修好了，但「接住之后怎么判」还有三个洞：

1. **去重按时间窗口算，不按物理事件算。**
   `MediaKeyPolicy.isDuplicate(now, lastHandledAt, 600ms)` 从**到达时间**去重。
   `input keyevent 85` 两次间隔 201ms（模拟器实测 204~206ms）时，第二次被当成
   「同一次按下的另一条路」吞掉 —— 用户快速连按两下只切换一次。
   验收明确判 FAIL（`tools/notes-r332.md` 里还把这个 600ms 当成正确行为）。

2. **「没有会话但 QQ 广播样本还在」被算作可下发。**
   `MusicController.canDispatchWithoutSession()` 为 QQ 车机版开后门：暂停后即使
   系统里没有它的会话，按 85 也会走 `sendQqControl()`，而那条通道最终是
   `startActivity(ACTION_VIEW)` —— **没在放歌时按旋钮仍然把 QQ 拉到台前**，
   BUG-02 并没有真正修死。第三百三十二轮的 AVD 日志里 `canDispatch=false`，
   说明当时 `track` 里没有 QQ 样本；但只要广播样本还在（刚暂停 / 进程未死），
   这条后门仍会命中。

3. **缓存的 controller 被当成「活动会话」。**
   `MusicSessionTracker.controller` 是缓存的（2.5s 周期重扫 + 会话回调维护）。
   播放器被 force-stop / 进程被杀后，系统立刻销毁会话，但 tracker 在下一次
   reconcile 之前还握着旧 `MediaController`。拿它当目标下发，系统会认为
   「目标会话已死」并回退到**最后一个媒体键接收者** —— 正是音乐 App 自己，
   于是**反而把它拉起来**。这条是 AVD 上复现出来的（`tools/notes-r332.md`
   的「无会话放行」只处理了 controller 为空，没处理 controller 过期）。

## 二、做法

### 2.1 去重改按 `(keyCode, downTime)`，不再有时间窗口

- 删除 `MediaKeyPolicy.DEDUP_WINDOW_MS` / `isDuplicate()`；
  新增纯函数：

  ```kotlin
  fun isSamePhysicalEvent(
      keyCode: Int, downTimeMs: Long,
      lastKeyCode: Int, lastDownTimeMs: Long,
  ): Boolean = downTimeMs > 0L && lastDownTimeMs > 0L &&
      downTimeMs == lastDownTimeMs && keyCode == lastKeyCode
  ```

  同一个 `KeyEvent` 从 Activity / MediaSession / 有序广播几条路到达时，
  `KeyEvent.downTime` 是驱动层打上的，几条路原样保留；两次独立按下即使只隔
  201ms，`downTime` 也必然不同。`downTime <= 0`（合成事件）时不去重。

- `MediaKeyRoute`：按下用 `isSamePhysicalEvent` 判「同一次物理按下的另一条路」；
  抬起优先用同一个 `downTime` 配对（长按超过 1.5s 也能正确吞掉），
  只有 `downTime` 不可用时才退回 `CONSUME_WINDOW_MS = 1500ms` 兜底。
  这样「去重」与「配对抬起」彻底解耦：前者精确到事件，后者仍有长按余量。

- `MusicController`：`lastMediaKeyAt` 换成 `lastMediaKeyCode + lastMediaKeyDownTimeMs`，
  `toggleFromMediaKey` / `setPlayingFromMediaKey` 都在下发前判一次。
  Route 已经判过一次，这里再判是防「将来新增来路」重复下发（第三百三十二轮
  就是在 Controller 里补的第二道闸）。

### 2.2 没有可用会话 → 一律吞掉，绝不拉起播放器

判据收敛成一条：`MusicSessionTracker.controllablePackage() != null`。

- `MediaKeyRoute.canDispatch` 只看它；为 null 时 `Decision.CONSUME`，
  理由「没有可下发的目标，吞掉且不拉起播放器」。
- `MusicController.toggleFromMediaKey` / `setPlayingFromMediaKey`：`pkg == null`
  直接返回 false，**删掉 QQ 广播特判**（`sendQqControl` / `startActivity` 那条）。
  `canDispatchWithoutSession()` 一并删除。
- `MusicSessionTracker.send()`（OEM 方控回调的落点）：删掉「来源还活着就
  `sendTargetedPlayEvent` 定向叫醒」与 QQ 广播分支。普通媒体键没有可用会话
  就什么都不做 —— 不转发、不发定向播放、更不 `PlayTarget.open()`。
  **唯一例外**是 `Origin.SOURCE_SELECTED`（用户在界面上明确选源），
  这条保留，否则「点一下播放器卡片」也会失效。
- 会话内 85 走 `playPauseFromMediaKey()`，不经 `playPause()` 的 800ms 连点仲裁；
  媒体键的连按是两次独立意图，与界面防手抖不是一回事。

### 2.3 缓存 controller 的活性校验（`MediaTargetLiveness`，新增）

纯逻辑（只吃 int + boolean，JVM 可测）：

```kotlin
fun hasPlayableState(state: Int?) =
    state != null && state != STATE_NONE && state != STATE_STOPPED

fun isUsable(playbackState: Int?, listedInActiveSessions: Boolean) =
    listedInActiveSessions && hasPlayableState(playbackState)
```

- `paused` 算有效（按 85 就该切回播放）；只有 `NONE` / `STOPPED` 算没目标。
- `MusicSessionTracker.controllableController()`：
  1. 先读 `controller.playbackState`；只有「可能可播放」时才去
     `MediaSessionManager.getActiveSessions()` 校验 token（省一次 binder，
     也避免无谓惊动系统服务）；
  2. 两道都过才返回 controller；
  3. 任一失败 → `dropDeadController()`：从 `records` 摘掉、反注册 callback、
     清 selectedToken、`requestRescan(debounceMs = 0)` 立刻重扫，本次按无会话处理。
- 枚举失败（权限被收回 / 系统服务异常）按**存活**处理，不能误杀正常会话。

### 2.4 改动文件

| 文件 | 改动 |
| --- | --- |
| `core/media/MediaKeyPolicy.kt` | 删 `DEDUP_WINDOW_MS` / `isDuplicate` / `shouldDispatchWithoutSession`；加 `isSamePhysicalEvent` |
| `core/media/MediaKeyRoute.kt` | 按下按 `downTime` 去重；抬起同 `downTime` 配对、1.5s 仅兜底；`canDispatch` 只看 `controllablePackage()` |
| `core/media/MediaKeyRuntime.kt` | 三处调用传 `event.downTime`（407–411 行） |
| `core/media/MusicController.kt` | 删 QQ 广播例外与 `canDispatchWithoutSession`；按 `(keyCode,downTime)` 去重；无会话返回 false |
| `core/media/MusicSessionTracker.kt` | 新增 `controllableController()` / `isSessionListed()` / `dropDeadController()`；`send()` 收敛为「无可用会话不动作」；新增 `playPauseFromMediaKey()` / `setPlayingFromMediaKey()` |
| `core/media/MediaTargetLiveness.kt` | **新增**：播放态 + active 列表的纯判定 |
| `test/.../MediaKeyPolicyTest.kt` | 重写：`isSamePhysicalEvent` 边界（同 downTime / 不同 downTime / 0 / 键码不同） |
| `test/.../MediaKeyRouteTest.kt` | 重写去重与配对用例，新增「201ms 两次独立按下都 HANDLE」回归 |
| `test/.../MediaTargetLivenessTest.kt` | **新增** 9 条：NONE/STOPPED/PAUSED/PLAYING/BUFFERING、listed 与否、Route 决策联动 |

> 统计：7 个文件修改 + 2 个文件新增，`355 insertions / 260 deletions`。

## 三、验证

### 3.1 单测

- 媒体包：`:app:testSystemUnitTest --tests "com.cardesk.launcher.core.media.*"` ——
  **703 / 0 失败**；其中 `MediaKeyPolicyTest` 10、`MediaKeyRouteTest` 20、
  `MediaTargetLivenessTest` 9。
- 全量：`:app:testSystemUnitTest --offline` —— **BUILD SUCCESSFUL**，
  **3239 tests / 0 failures / 0 errors / 0 skipped**（比第三百三十二轮的 3232 多 7 条）。
- 合规：`bash tools/check_no_external_mentions.sh` 通过（无新增命中）。

### 3.2 系统包 + AVD 端到端

产物：`assembleSystem -PcardeskPackage=com.ecarx.cardesk
-PcardeskPlatformKeyDir=/Users/roy/Documents/desktopapp/cardesk/platform-key --offline`
→ `app/build/outputs/apk/system/app-system.apk`；
aapt：`package=com.ecarx.cardesk versionCode=4381 versionName=2.0.20-preview-system`。
`adb -s emulator-5560 install -r -d` 安装成功（AVD `cardesk28`，API 28，1920×1080）。

启动：`am start -n com.ecarx.cardesk/com.cardesk.launcher.MainActivity`
（类名是 `com.cardesk.launcher.MainActivity`，**不带**前导点）。
日志确认 `媒体键接管：已激活（前台持有 MediaSession） owner=MainActivity
active=true receiver=true`，`dumpsys media_session` 里 `CarDeskMediaKey active=true`。

**取证 A：没有会话时按 85，只吞掉、不拉起（BUG-02）**

```bash
adb shell am force-stop com.tencent.qqmusiccar
adb shell am force-stop com.luna.music.car
adb shell am force-stop com.netease.cloudmusic.iot
adb shell am force-stop com.android.music
adb shell am force-stop ecarx.xsf.mediacenter
adb shell input keyevent 85
```

- `dumpsys media_session` 只剩 telecom(inactive) 与 CarDesk(active)；
  `pidof com.tencent.qqmusiccar com.luna.music.car` 为空。
- 日志 15:34:44.991：

  ```
  媒体键接管：按键 key=85 action=DOWN path=ACTIVITY foreground=true
  hasSession=false canDispatch=false decision=CONSUME
  reason=按下：没有可下发的目标，吞掉且不拉起播放器
  媒体键接管：按键 key=85 action=UP  ... decision=CONSUME reason=配对的抬起（按下时已接住）
  ```

- `mResumedActivity` 仍是 CarDesk，QQ / Luna 进程仍为空 → **PASS**。

**取证 B：暂停后按 85 恢复（BUG-03）**

```bash
adb shell monkey -p com.tencent.qqmusiccar 1     # 起播，state=3
# 把 CarDesk 拉回前台（会话 active）
adb shell input keyevent 127                     # 绝对暂停
adb shell input keyevent 85                      # 切换
```

- 127 日志：「媒体键（绝对语义）：设置播放态 desired=false」→ route `HANDLE`；
  QQ state=2（paused，position 112176）。
- 85 日志：「媒体键：切换当前会话」
  「播放/暂停指令（媒体键，不参与连点仲裁）… state=2 displayed=false
  observed=false desired=true force=false」→ state=3，position 112319
  （原位置续播，没有重头放）→ **PASS**。

**取证 C：201ms 连按两次，算两次（本轮核心回归）**

```bash
adb shell 'input keyevent 85; sleep 0.073; input keyevent 85'
```

（`sleep 0.073` 是补偿 `input` 进程启动约 130ms；实测两条 DOWN 相隔 204~206ms，
与 201ms 的验收口径等价。之前 `sleep 0.201` 实测 329ms 也是两次 HANDLE。）

- 两条 DOWN 日志：15:36:26.831、15:36:27.037，间隔 **206ms**；
  两条都是 `decision=HANDLE reason=按下：有可下发的目标`，
  各自触发一次「切换当前会话」（desired=false 再 desired=true）。
- 最终 state=3（playing），`logcat` 里 FATAL / AndroidRuntime 崩溃 **0** 条。
- 旧 600ms 窗口会把第二下吞掉 → 本轮修复的关键证据。

### 3.3 环境限制

- 模拟器只能注入 `Path.ACTIVITY`（`input keyevent` 走窗口）。`Path.SESSION` /
  `Path.BROADCAST` 在代码里走同一个 `handleKeyEvent`，但**没有单独做端到端**；
  真车方控 85 是 `MEDIA_BUTTON` 有序广播（`Path.BROADCAST`），需要实车复测。
- `input keyevent` 的 `downTime` 由系统注入，能验证去重；真车 OEM 广播里的
  `KeyEvent.downTime` 是否为 0 需要看日志确认（见风险 1）。

## 四、风险与回退

1. **`downTime` 为 0 的车机**：去重会失效，同一次按下从多条路到达时可能执行
   两次。抬起配对仍有 1.5s 兜底，但「按一下切两次」会回来。真车首日看
   `媒体键接管` 日志里的 `downTime`（本轮日志没打，必要时补一行）。
2. **`STATE_STOPPED` 被判成无目标**：某些播放器停止后按 85 不再能唤醒。
   这是验收「没有会话不拉起」的直接代价；若产品要求「停止后按一下也能播」，
   需要放开 `STOPPED`，并承担「拉起 App」的风险。
3. **QQ 暂停即销毁会话的车型**：本轮把「广播样本仍在」算作可下发的后门删了。
   若真车 QQ 暂停后 `getActiveSessions()` 里没有它的 token，85 会被吞掉，
   **无法恢复**——这是「无会话绝不拉起」与「暂停可恢复」的边界，当前选择前者优先。
   AVD 上 QQ 暂停后会话仍在（state=2、listed=true），恢复 PASS；真车必须复测
   BUG-03 的暂停/恢复。若真车复现「暂停即销毁」，备选方案是只对**我们自己刚
   暂停过**的目标发定向 play 广播（不 `startActivity`），而不是恢复旧后门。
4. **每次按键多一次 binder**：`getActiveSessions()` 仅在 playbackState 可能可播放
   时调用，频率低；枚举失败按存活处理，不会误杀。
5. **回退**：改动集中在 5 个媒体文件 + 2 个测试文件；`git revert` 单个提交即可
   回到第三百三十二轮行为（600ms 去重 + QQ 广播后门）。

## 五、结论

- 快速连按（201ms 量级）从「吞掉第二下」变成「两次独立 HANDLE」，AVD 实测 206ms。
- 无会话按 85：`CONSUME`，不转发、不 `startActivity`、播放器进程保持为空。
- 暂停后按 85：原位置恢复（AVD position 112176 → 112319）。
- 全量 3239 单测通过，系统包 `2.0.20-preview-system` 已装 AVD，0 FATAL。
- **实车复测仍是最终判据**，重点：OEM 广播的 `downTime`、QQ 暂停后会话是否存活。
