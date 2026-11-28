# 第三百二十一轮：修「全屏打开应用 → 直接切导航页」画中画黑屏

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`。

## 一、背景（用户报的一条）

> 通过 dock 栏打开地图，默认全屏显示；然后再切到导航页，画中画是黑屏的。

和第 319 轮修过的「切到其它页较久后回来仍黑、不自愈」不是同一条：
那条是**输出面（VirtualDisplay 的 surface）丢了**，第 306 轮的 `checkDisplaySurface` 已经能救；
这条输出面是**健康**的，黑的原因是**承载应用的 task 根本不在我们的虚拟屏上**。

## 二、复现（AVD 5572，设备坐标 1920×1080）

Dock 命中区在设备 `y=968..1080`，按键中心 `y=1024`：

| 动作 | 坐标 | 说明 |
| --- | --- | --- |
| 首页键 | `(143, 1024)` | 回首页 |
| 分屏/导航键 | `(282, 1024)` | 切导航页 |
| 快捷应用·地图 | `(1764, 1024)` | `launchQuickApp` 全屏拉起 |

**能稳定复现的最短序列**：

1. 在导航页（`page=1`，画中画正常显示地图）；
2. 点 Dock 首页键回首页；
3. 点 Dock 快捷应用·地图 → 应用**全屏**（`launchQuickApp` 走 `FLAG_ACTIVITY_NEW_TASK`，task 落在主屏）；
4. **不先回首页**，直接点 Dock 分屏键切导航页；
5. ⇒ 导航页右侧画中画**纯黑**，且此后不再恢复（截图 `r321-01-before-black.png`）。

关键日志：

```
承载面销毁 pkg=… times=1
承载面重建，判不准 task 在哪个屏，按「没黑」处理，不重新拉起 pkg=… times=2 state=UNKNOWN vid=30
画中画虚拟显示器 id our=30 pkg=… role=主画
（此后没有任何唤醒 / 自愈日志）
```

`dumpsys activity activities` 实锤：

- `Display #30`（`ActivityViewVirtualDisplay` 1166x883，state ON，owner `com.ecarx.cardesk`）**`stacks=0`**；
- 地图 task 137 在 **`Display #0` 的 `Stack #89`**（standard fullscreen）。

注意「先回首页再切导航页」这条老路径**不黑**：回首页时桌面走 `onStop`，
`MainActivity.onHostActivityPaused` 会触发一次搬移守护，把 task 搬回虚拟屏（第 224 轮那套）。

## 三、根因

`ActivityEmbed.hostTaskInfo` 判「task 在哪块屏」用的是 `RunningTaskInfo.displayId`：

```kotlin
// ActivityEmbed.displayIdOfTask(task)
runCatching { task.javaClass.getField("displayId").getInt(task) }.getOrNull()
```

**API 28 的 `RunningTaskInfo` 没有 `displayId` 字段**（AOSP 10 才有；本镜像实测字段列表见日志
`fields=…baseActivity,configuration,description,id,lastActiveTime,numActivities,numRunning,resizeMode,stackId,…`）
⇒ `displayIds` 恒为 `[null]` ⇒ `HostTaskDisplay.stateOf` 恒走 `sawUnknown` 分支 ⇒ **`state` 恒为 `UNKNOWN`**。

后果是三条一起哑掉：

1. `ReadyStarter.onSurfaceCreated` 里 `shouldRelaunch(UNKNOWN) == false` ⇒ 「判不准 ⇒ 不重新拉起」，
   task 留在主屏，虚拟屏空着 ⇒ 黑；
2. `PipBlackHeal` 只认「明确 `OFF_OUR_DISPLAY`」这一个权威判据 ⇒ 黑屏自愈也拿不到证据；
3. `resumeHostedTask` 只唤醒「已经在我们虚拟屏上的栈」，找不到就 `?: return false`
   —— **静默失败、一行日志都没有**。

第 224 轮的 `HostTaskMigration` 其实已经有 API 28 的旁路判据（`RunningTaskInfo.configuration`
的 `screenWidthDp`：等于虚拟屏宽 = 在我们屏上、等于主屏宽 = 不在），但它只在「启动/onPause」时被调度，
**承载面重建这条路上没人调它**。

## 四、改动

### 1) 判据补「宽度」证据（`core/HostTaskDisplay.kt`、`core/HostTaskMigrator.kt`）

- `HostTaskMigrator` 抽出纯函数 `screenVerdict(taskWidthDp, ourWidthDp, mainWidthDp): Boolean?`
  （`null` = 不知道；`true` = 在我们屏；`false` = 在别的屏），`isOnOurDisplay` 的宽度分支改调它，
  避免两处宽度规则各写一遍。
- `HostTaskDisplay.stateOf` 增加**缺省参数** `taskWidthsDp / ourWidthDp / mainWidthDp`：
  `displayId` 读得到时照旧按 `displayId` 判（API 29+ 行为不变）；
  读不到时用同一套宽度规则分类，**都读不到仍然是 `UNKNOWN`**（保守：不知道就不动）。
  老调用方不传参数 ⇒ 第 319 轮及以前的行为一字不差。

### 2) 承载面重建时「搬屏」而不是「重拉」（`ui/embed/ActivityEmbed.kt`）

`hostTaskInfo` 把 `taskWidthsDp`、我们虚拟屏宽、主屏宽一起喂给 `stateOf`。
`ReadyStarter.onSurfaceCreated` 在 `state == OFF_OUR_DISPLAY` 时新增一条分支：

```
承载面重建，承载任务在别的屏上，搬回虚拟屏（不重拉应用）
→ HostTaskMigration.schedule(view, pkg)
→ onSurfaceRebuiltListener?.invoke()   // 挂一次补 onResume
```

**为什么不用原来的 relaunch**：`startActivity` 是「重新拉起承载应用」，
用户正看着的应用会被踢回启动页/首页；搬屏只换 display，应用状态与画面都保留。

### 3) 可见态复查也查 task 归属（`ui/pip/PipSurface.kt`）

- `surfaceRecheck`（回导航页后 500ms）在查完输出面之后再查一次 task 归属；
- 新增 `ensureHostTaskOnOurDisplay(tag, wake = true)`：明确判到 `OFF_OUR_DISPLAY` 才
  `HostTaskMigration.schedule` 搬回，搬完按需挂一次唤醒（唤醒失败兜底那条 `wake = false`，避免来回打转）；
- `resumeWakeRunnable` 重试用尽原来什么都不做 ⇒ 现在落到 `ensureHostTaskOnOurDisplay("唤醒失败兜底", wake = false)`：
  「唤醒不到我们屏上的栈」本身就是在说 task 在别处。

### 4) 单测（`HostTaskDisplayTest.kt`）

新增「第321轮：宽度证据」7 条：宽度==我们屏→`ON_OUR_DISPLAY`；==主屏→`OFF_OUR_DISPLAY`；
都不像→`UNKNOWN`；不传宽度/宽度 null→`UNKNOWN`（老行为不变）；`displayId` 优先于宽度；
多 task 里有一个在我们屏→`ON`；`migrating` 期间宽度也不救→`UNKNOWN`。

## 五、改动文件

| 文件 | 改动 |
| --- | --- |
| `app/src/main/java/com/cardesk/launcher/core/HostTaskMigrator.kt` | 抽 `screenVerdict` 纯函数，`isOnOurDisplay` 复用 |
| `app/src/main/java/com/cardesk/launcher/core/HostTaskDisplay.kt` | `stateOf` 增宽度证据参数（缺省不改变老行为） |
| `app/src/main/java/com/cardesk/launcher/ui/embed/HostTaskMigration.kt` | 新增 `taskWidthDp` / `ourDisplayWidthDp` / `mainDisplayWidthDp` |
| `app/src/main/java/com/cardesk/launcher/ui/embed/ActivityEmbed.kt` | `HostTaskInfo.taskWidthsDp`；`hostTaskInfo` 传宽度证据；`ReadyStarter` 改「搬屏不重拉」 |
| `app/src/main/java/com/cardesk/launcher/ui/pip/PipSurface.kt` | `surfaceRecheck` 查 task 归属；`ensureHostTaskOnOurDisplay`；唤醒失败兜底搬屏 |
| `app/src/test/java/com/cardesk/launcher/core/HostTaskDisplayTest.kt` | 宽度证据 7 条 + 老用例补断言 |

## 六、实测（`emulator-5572`）

- 单测：`gradle testSystemUnitTest --offline` ⇒ **2961 例 / 0 失败 / 0 错误 / 0 跳过**（299 个结果文件）。
- 出包：`gradle assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline` 通过，装 5572 后
  `logcat` 里 `FATAL EXCEPTION` / `E AndroidRuntime` **0 条**。
- 复现序列（直接切页，原黑屏路径）：

  ```
  承载面重建，承载任务在别的屏上，搬回虚拟屏（不重拉应用） … times=2 vid=31
  承载任务跑到别的屏上，优先搬它 … task=137 stack=91 size=1920x904
  承载任务搬到我们的虚拟屏 … api=STACK_TO_DISPLAY task=137 stack=91 from=null to=31
  唤醒画中画承载任务（补一次 onResume） … display=31 stack=91 task=137 api=setFocusedStack
  画中画可见唤醒完成 … tag=承载面重建
  ```

  截图 `r321-02-after-direct-split.png`：画中画正常显示地图。
- 「先回首页再切页」老路径：日志同样是搬屏 + 唤醒（`to=31`），截图 `r321-03-after-home-path.png` 正常。
- 冷启动（`am force-stop` 后重新拉起桌面）→ 进导航页：搬屏到 `to=32` + 唤醒成功，
  截图 `r321-04-cold-start-nav.png` 正常。
- 日志里「唤醒失败兜底」「画中画承载任务在别的屏上」两条都**没有出现**（0 次）：
  说明承载面重建那条路已经一次搬到位，兜底没有被打到。

## 七、诚实缺口

1. 宽度证据只在「task 宽 == 我们虚拟屏宽」或「== 主屏宽」时给结论；分辨率/DPI 变化导致
   task 配置宽是第三个值时会退回 `UNKNOWN`（保守不动）。本镜像实测两个值分别是 1166 与 1920。
2. 画中画里显示的是被搬回来的应用**当前界面**：全屏拉起时应用停在启动/搜索页，
   所以画中画里看到的是搜索页而不是巡航图 —— 这是应用自身状态，不属于本次黑屏问题。
3. 只在本机车机复原 AVD（1920×1080 / 160dpi）验证；真车（1920×968、不同 insets）上
   `screenWidthDp` 的实际取值待上机确认。
4. 没有改 `resumeHostedTask` 本身：它仍然只唤醒「已在我们屏上的栈」，
   「task 在别处」这件事现在由外层三条路（承载面重建 / 可见态复查 / 唤醒失败兜底）各自搬屏。

## 八、截图

| 文件 | 内容 |
| --- | --- |
| `emu-verify/shots-r321/r321-01-before-black.png` | 修复前：全屏拉起 → 直接切导航页，画中画纯黑 |
| `emu-verify/shots-r321/r321-02-after-direct-split.png` | 修复后：同一序列，画中画正常显示地图 |
| `emu-verify/shots-r321/r321-03-after-home-path.png` | 修复后：先回首页再切页（老路径）仍正常 |
| `emu-verify/shots-r321/r321-04-cold-start-nav.png` | 修复后：桌面冷启动直接进导航页，画中画正常 |
