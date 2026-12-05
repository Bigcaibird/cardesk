# 第三百三十四轮：切页时 dock 栏样式不再变 + 蓝牙音乐播放键不再跳

> 用户反馈（2026-12-05，实车领克 dcy11 / Android 9）：
>
> 1. **切换页面时 dock 栏样式会被改变**，像是 dock 栏下面多了一层什么；
> 2. **连接蓝牙音乐，音乐卡片播放按钮一直在播放和暂停跳动**。
>
> 依据：实车诊断包 `cardesk-logs-20261205-075542.zip`。
> 验证环境：车机复原 AVD `Lynkco_820A_car15_arm64`（端口 5572）。

## 一、问题一：dock 栏样式在切页时变

### 1.1 根因：底色决策用的是**焦点**口径

全局 Dock 面板（`TYPE_NAVIGATION_BAR_PANEL`，2024）可见态的**根背景**由纯函数
`DockBackdropPolicy.mode()` 决定，三档：`WALLPAPER`（壁纸底＋羽化毛玻璃）／
`TRANSPARENT`（真透明）／`OPAQUE`（一条实色）。

旧判据是 `homeForeground` —— 那是**焦点**口径（`onResume`/`onPause`）：

```kotlin
!homeForeground -> DockBackdropMode.OPAQUE   // ← 焦点一丢就换成实色
```

切到导航页时，画中画承载面（`ActivityView`）把焦点抢走 → 桌面走 `onPause`
→ `homeForeground=false` ⇒ 根背景从 `WALLPAPER` 翻成 `OPAQUE`
⇒ **dock 栏整条换了个样子**（羽化模糊的顶部 alpha=0，那里直接露出实色底，
看上去就是「多了一层」）；切回首页又翻回去。

实车证据（诊断包 `cardesk-logs-20261205`，07:54:41 起的切页现场）：

```
07:54:41.362 I CarDesk/Dock : 全局 Dock 可见性 visible=true … homeForeground=false immersiveApp=false
07:54:42.387 I CarDesk/Dock : 全局 Dock 可见性 visible=true … homeForeground=true  immersiveApp=false
07:54:43.331 I CarDesk/Dock : 全局 Dock 页号同步 page=0
```

同一份诊断包里该车的设置是 `dock_style = 1`（**通透极简**）＋
`dockbar_hide_dock = true` ＋ 预留区已生效（窗口类型 2024），
正是「会翻色」的那一套组合；经典样式恒为 `OPAQUE`，看不到这个现象。

### 1.2 做法：判据换成**窗口**口径

切页期间**桌面窗口一直亮在屏幕上**（用户眼前就是我们的桌面），
只有别的 App 全屏盖上来才会 `onStop` ⇒ 判据必须用
`HomeForeground.isOnScreen`（`onStart`/`onStop` 口径），不是焦点。

- `DockBackdropPolicy.mode(nativeInsets, desktopOnScreen, minimalStyle, hasWallpaper)`：
  `!desktopOnScreen → OPAQUE`（别的 App 盖上来了，壁纸底跟画面无关）；
  其余不变（预留区生效时**永远不透明**这条不变量不变）。
- `GlobalDockService.applyVisibleBackdrop()` 传 `desktopOnScreen = homeOnScreen`。
- `GlobalDockService.setHomeOnScreen()` 变化时补一次 `updateVisibility()`
  —— 底色现在依赖这个信号，回来时必须重算。
- 新增诊断日志「可见态底色」（mode / desktopOnScreen / homeForeground /
  nativeInsets / minimal），实车再报「dock 样式会变」时能一眼看出判成了哪一档。

> 顺带一提：`GlobalDockService` 的风量键早就按窗口口径分流（`DockFanPolicy`），
> 这次是同一类判据的第二次统一。

## 二、问题二：蓝牙音乐播放/暂停键一直跳

### 2.1 根因一：两条路径各写各的播放态

界面的播放态有**两个**写入口，判据却不一样：

| 路径 | 触发 | 判据 |
| --- | --- | --- |
| `MusicSessionTracker.pushProgress()` | 200ms 一拍 | `PlaybackStateHold` 迟滞 ＋ `PlaybackUiPolicy` 停滞判据 |
| `MusicSessionTracker.pushMetadata()` | 会话推 metadata 时 | **会话原始 PlaybackState**，不迟滞、不判停滞 |

蓝牙会话（`com.android.bluetooth` / AVRCP）每 0.3~1s 补发一次 metadata，
两条路一交替，**同一个会话能给出相反的结论** ⇒ 播放键在两者之间来回跳。

实车日志里这一段很清楚（`cardesk-logs-20261205` 07:49 起的蓝牙窗口）：

```
07:49:13.103 D CarDesk/Media : 会话曲目推送（内容未变） pkg=com.android.bluetooth title=黑街 positionMs=81084
07:49:13.271 D CarDesk/Media : 进度外推 pkg=com.android.bluetooth observedMs=81258 … 
07:49:13.271 D CarDesk/Media : 播放进度推送 pkg=com.android.bluetooth playing=false positionMs=81258
```

元数据路推的是会话原始态（PLAYING），进度路推的是迟滞后���结论（false），
界面每 200ms~1s 被两条路各改一次。

### 2.2 根因二：停滞判据把蓝牙会话误判成「卡住」

旧判据（`isStalled`）是「比上一次**有推进**的位置多走 `STALL_ADVANCE_MS`（200ms，
**严格大于**）才算推进」。

而蓝牙 AVRCP 的位置**正好按真实时间 1:1 往前走**（真车日志里每拍约 200ms），
正好卡在 `> 200` 的边界上 ⇒ 经常被判成「这一拍没推进」⇒ 锚点不刷新
⇒ 2.5s 后误判「卡住」⇒ 界面被改判成暂停，**而歌其实在放**。

另有一处：`applyOptimisticTransport()` 在乐观暂停时把停滞锚点写成 `0L`
（= 1970 年），于是下一拍只要位置没走满 200ms，停滞判据立刻报「卡了几小时」。

### 2.3 做法：播放态只留**一个决策口**，位置是地面真相

1. **单一决策口**：`PlaybackStateHold.peek()` 暴露「已经定好的结论」，
   `pushMetadata()` 不再自己判播放态，改用它 ⇒ 两个入口从此一个口径。
   位置同理：元数据路推**外推后**的位置（换歌时例外，回到会话给的值），
   不再和进度路一个推原始、一个推外推，进度条/歌词不再来回跳。
2. **停滞判据改成「跟不跟得上真实时间」**：位置相对窗口起点至少走了一半
   （或 ≥200ms）才算推进；完全不动、只抖几毫秒仍然判成「卡住」
   （那条判据是「显示播放却没声音」的头号原因，不能丢）。
3. **位置是地面真相**：`PlaybackUiPolicy.uiPlaying(observedPlaying, advancing, stalledMs)` ——
   位置在推进就算在放（**哪怕会话说暂停**，蓝牙就靠这条稳住），
   位置长时间不动才判暂停（哪怕会话说在放）。
   推进与否与会话自报的状态**无关**，于是会话自报状态自己翻也翻不动界面。
4. **乐观操作后重新锚点**：不再写 `0L`，改成「位置记成未知、下一拍由
   `isStalled` 自己开窗口」。

### 2.4 诊断增强

`进度外推` 日志多带三个字段：`stalledMs`（停滞多久）、`advancing`（位置还在不在走）、
`held`（迟滞后的结论）。「会话说在放、界面却说暂停」时，这一行就能把两条判据的输入全带出来。

## 三、改动文件

| 文件 | 改动 |
| --- | --- |
| `core/dock/DockBackdrop.kt` | `mode()` 判据由 `homeForeground` 改成 `desktopOnScreen`；补「为什么不能用焦点」的说明 |
| `core/dock/GlobalDockService.kt` | 传 `desktopOnScreen`；`setHomeOnScreen()` 触发底色重算；新增「可见态底色」日志 |
| `core/media/MusicSessionTracker.kt` | `pushMetadata()` 改用 `decidedPlaying()`（取 `PlaybackStateHold.peek()`）与统一位置；`isStalled()` 改成「跟得上真实时间」并输出 `positionAdvancing`；乐观操作重新锚点；诊断日志加字段 |
| `core/media/PlaybackStateHold.kt` | 新增 `peek()` |
| `core/media/PlaybackUiPolicy.kt` | `uiPlaying(observedPlaying, advancing, stalledMs)`：位置是地面真相 |
| `test/.../DockBackdropPolicyTest.kt` | 改用 `desktopOnScreen`；新增「来回切页底色完全不变」「桌面窗口离开屏幕时铺实色」 |
| `test/.../PlaybackUiPolicyTest.kt` | 新增「会话说暂停但位置在推进 ⇒ 在放」「会话说在放但位置冻住 ⇒ 停滞后判暂停」 |

> 统计：7 个文件修改，`255 insertions / 46 deletions`。

## 四、验证

### 4.1 单测

全量 `:app:testSystemUnitTest --offline` —— **BUILD SUCCESSFUL**，0 失败。

### 4.2 AVD 复现与对照（车机复原 AVD，端口 5572）

给工作区的 `media-probe` 探针加了三个开关，用来复刻蓝牙会话的行为：
`--es tick 200`（200ms 推一次 state）、`--es metaEvery 400`（400ms 补发一次 metadata）、
`--es flap 4000`（上报的播放态每 4s 翻一次；位置照常 1:1 前进），
并让探针在后台也继续推送（真车蓝牙会话就是后台持续推的）。

会话形态用 `dumpsys media_session` 核对过，**与真车蓝牙一致**：

```
state=PlaybackState {state=2, position=15603, … speed=1.0}   ← PAUSED，但位置在走
state=PlaybackState {state=3, position=16990, … speed=1.0}   ← PLAYING
state=PlaybackState {state=3, position=18727, … speed=1.0}
```

**取证 A：修复前 —— 播放键确实在跳**（连续 10 帧，间隔 1s）

```
⏸  ▶  ▶  ▶  ▶  ⏸  ⏸  ⏸  ⏸
```

**取证 B：修复后 —— 同一场景 10 帧全部稳定在 ⏸（播放中）**，一次都没跳。

**取证 C：dock 底色在「桌面失焦但窗口仍在」时不再变**

用 AVD 上能复刻实车条件的路径（承载应用抢焦点 → 桌面 `onPause`，
`homeForeground=false` 而 `desktopOnScreen=true`），修复版日志：

```
15:43:14.792 I CarDesk/Dock : 可见态底色 mode=WALLPAPER desktopOnScreen=true homeForeground=false nativeInsets=true minimal=true
15:43:14.839 I CarDesk/Dock : 可见态底色 mode=WALLPAPER desktopOnScreen=true homeForeground=true  …
15:43:15.136 I CarDesk/Dock : 可见态底色 mode=WALLPAPER desktopOnScreen=true homeForeground=false …
```

焦点来回翻，底色**恒为 `WALLPAPER`**（旧逻辑这里会在 `WALLPAPER` ⇄ `OPAQUE` 之间闪）。

**取证 D：切页前后 dock 区域像素一致**

场景页 / 导航页 / 切回场景页三张截图，dock 区顶行（y=968）均值完全相同
（`[11.0 21.54 30.28]`），底色没有跟着页面变。

### 4.3 其它

- `FATAL EXCEPTION / E AndroidRuntime` 计数 **0**；`logcat -b crash` 为空。
- 全局 Dock 窗口（`CarDesk 全局 Dock`，2024）正常存在，`mFocusedWindow` 指向桌面。
- 装的是平台签名 system 包（`com.ecarx.cardesk`，uid 1000）。

## 五、风险与回退

1. **「位置在推进就当在放」可能把真暂停判成在放**：只在会话自报 PAUSED
   **且**位置仍在推进时才会这样；真暂停时位置是停的。极端情况（某个 App 暂停后
   仍持续上报位置）会显示成播放中 —— 真车若遇到，看「进度外推」日志的
   `advancing` 字段即可定位。
2. **停滞判据放宽**（200ms 绝对 → 跟得上真实时间）：真的卡死的会话要更久
   （>6s）才改判暂停，比旧判据略钝；「显示播放却没声音」的提示会晚几秒。
3. **dock 底色改用窗口口径**：别的 App 盖上来（`onStop`）时铺实色，
   与旧行为一致；只有「桌面窗口还在、只是焦点被承载面抢走」这一种从实色变回壁纸底 ——
   这正是本次要修的。
4. **回退**：改动集中在 5 个源文件 + 2 个测试文件，`git revert` 单个提交即可。

## 六、结论

- 切页时 dock 栏不再换样式：底色决策从焦点口径换成窗口口径，实测焦点翻转时
  `mode=WALLPAPER` 恒定，dock 顶行像素逐页一致。
- 蓝牙音乐播放/暂停键不再跳：播放态只剩一个决策口，位置为地面真相；
  修复前 10 帧跳 4 次，修复后 10 帧一次不跳。
- 全量单测通过，系统包已装 AVD 实测，0 FATAL。
- **实车复测仍是最终判据**：重点看切页时 dock 栏是否还是一条（不再出现实色带），
  以及蓝牙音乐播放键是否稳定停在 ⏸。
