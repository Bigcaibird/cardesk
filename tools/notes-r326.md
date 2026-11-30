# 第三百二十六轮：首页音乐卡与 Dock 音乐控件支持单指左右滑动切歌

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，冷启动），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`（全量 2980 / 0 / 0）。
背景：Dock 媒体卡在第三十九轮就有「左右滑动切歌」，但只在**整卡**上布防；首页音乐卡（首页底部第二张卡）
此前完全没有任何滑动手势。本轮把两处的单指左右滑统一到同一套方向口径与阈值上。

## 一、需求（用户原话）

> 为桌面首页的音乐卡片和 dock 栏的音乐控件增加单指左右滑动切换上下曲的功能。

## 二、方案

- **方向口径与 Dock 既有实现保持一致**：左滑 = 下一首，右滑 = 上一首。
- **判定收进纯逻辑** `core/MusicCardSwipe.kt`（和 `core/PageGesture.kt` 同一种写法）：
  `TRIGGER_PX = 24f`、`AXIS_RATIO = 1.5f`、`MAX_OFFSET_PX = 40f`、`OFFSET_RATIO = 0.4f`，
  `step()` 返回 `1` / `-1` / `0`，`offset()` 给跟手阻尼位移（夹在 ±40 设计 px）。
- **首页音乐卡**（`ui/pages/ScenePage.kt`，整页自绘 Canvas）：
  - `ACTION_DOWN` 落在 `hits["musicCard"]` 上才布防；
  - `ACTION_MOVE` 在**所有拖拽分支之前**先判横滑，成立后立刻收掉长按拖拽态、禁止父容器抢触摸、跟手平移并 `invalidate()`；
  - `ACTION_UP` 过阈值就落日志 + 回调 `onMediaNext` / `onMediaPrev`，未过阈值什么都不做（避免误触播放键）；
  - `drawMusicCard()` 内容层 `canvas.translate(offset, 0)`（卡片底与裁切区不动），并在卡片右上角画方向提示胶囊。
- **Dock 音乐控件**（`ui/shell/DockBarView.kt`）：滑动布防从 `key == "media"` 扩到
  `media / play / mediaNext / mediaPrev` —— 从播放键、上一首/下一首圆形命中区上起手也能滑，
  松手位移小于 `SWIPE_TRIGGER_PX = 8` 时仍走原点击分支（点击手感不变）。
- **接线**（`ui/LauncherView.kt`）：`onMediaNext = { MusicController.get().next(); refresh() }`、
  `onMediaPrev = { MusicController.get().previous(); refresh() }`，与 Dock 共用同一下发通道。

## 三、改动

### 3.1 新增 `core/MusicCardSwipe.kt`

- `step(dx, dy, threshold, axisRatio)`：位移够远（≥24）且够横（|dx| > |dy|×1.5）才出手势结论；
- `isSwiping(...)`：手势是否已成立（同阈值，但不分左右）；
- `offset(dx, maxOffset)`：`(dx × 0.4)` 再夹到 ±40；
- `hintText(dx)`：`下一首` / `上一首`；`directionName(step)`：`next` / `prev` / `""`（落盘用）。

### 3.2 `ui/pages/ScenePage.kt`

- 回调 `onMediaNext` / `onMediaPrev`（紧随 `onPlayPause`）；
- 手势状态 `musicSwipeArmed` / `musicSwipeActive` / `musicSwipeOffset`；
- `ACTION_DOWN` 布防、`ACTION_MOVE` 判定 + 接管、`ACTION_UP` 触发、`ACTION_CANCEL` 复位；
- **慢速起手的坑**：按下超过 500ms 时卡片长按拖拽已经成立，滑动一旦成立必须显式
  `longPressFired = false`、`dragId = null`、`animateDragLift(false)` 等把拖拽态收干净，
  否则卡会带着拖拽描边滑走（截图见 02/03 已无描边）；
- `drawMusicCard()`：内容跟手平移（卡片底不动）；新增 `drawMusicSwipeHint()`，
  提示胶囊贴**卡片右上角**（初版贴右缘中心会压住播放环，已改），透明度随位移淡入。

### 3.3 `ui/shell/DockBarView.kt`

`ACTION_DOWN` 的布防条件扩展为 `media / play / mediaNext / mediaPrev`；长按调度仍只对
`home / split / media / quick*`（播放键与上下曲键的长按行为保持不变）。

### 3.4 `ui/LauncherView.kt`

首页 `ScenePage` 两个新回调接 `MusicController.next()` / `previous()`。

### 3.5 新增 `app/src/test/java/com/cardesk/launcher/core/MusicCardSwipeTest.kt`（10 例）

| 用例 | 期望 |
|---|---|
| 左滑 / 右滑 | `1` / `-1` |
| 阈值内（23.9） | `0` |
| 正好 24 | 触发（边界包含） |
| 斜滑（40,40） | `0` |
| 够横（40,10） | 触发 |
| `isSwiping` 与 `step` 口径一致 | 是 |
| `offset` 阻尼 0.4 + 夹取 ±40 | `-8 / 4 / ±40` |
| `hintText` / `directionName` | `下一首 / 上一首`、`next / prev / ""` |

## 四、实测（AVD 5572，`2.0.8-preview-system` / code 4369）

播放器：AVD 上的音乐应用（登录态可用，真在播），歌名/封面/进度都会跟着变，便于判读。

坐标（1920×1080 实测）：首页音乐卡 `x 382..854 / y 803..953`，播放键命中区中心 `(804, 889)`（±28）；
Dock 音乐控件 `y=1024`，播放键中心 ≈`700`、下一首 ≈`720..760`、整卡 ≈`576`（点它会拉起当前音乐 App）。

| # | 动作 | 结果 |
|---|---|---|
| 1 | 首页卡左滑 `700→420`（220ms） | `音乐卡滑动切歌 dir=next` → `切歌指令：下一首` → `切歌（用户指令）` ✅ |
| 2 | 首页卡右滑 `420→700` | `dir=prev` → `切歌指令：上一首` ✅ |
| 3 | **从首页卡播放键起手**左滑 `804→600` | `dir=next`，且**没有**播放/暂停指令（播放键没被误触） ✅ |
| 4 | 点播放键两次 `(804,889)` | `音乐卡播放暂停点击` → `playing=false` → 再点 → `playing=true` ✅ |
| 5 | Dock 媒体卡左滑 `560→360, y=1022` | `Dock 媒体卡滑动切歌 dir=next` → 下一首 ✅ |
| 6 | **从 Dock 播放键起手**左滑 `700→480` | `滑动切歌 dir=next`，无播放/暂停 ✅ |
| 7 | **从 Dock 下一首键起手**左滑 `750→540` | `滑动切歌 dir=next`，不触发点击 ✅ |
| 8 | 点 Dock 下一首键 `(720,1024)` | `Dock 按键点击 key=mediaNext` → 下一首 ✅ |
| 9 | 慢速起手（5s 滑动） | 手势成立后拖拽描边消失，内容跟手 + 右上角提示胶囊 ✅ |

- 手势成立日志：`音乐卡滑动切歌开始 dx=… dy=…`（DEBUG）；落盘事件：
  `[EVT] 音乐卡滑动切歌 dir=next/prev dx=… dy=… card=music title=…`。
- 进程 crash buffer `FATAL EXCEPTION` 计数 **0**；cardesk `pid` 全程不变（19626）。
- 截图：`emu-verify/shots-r326/r326-01-home-music-card.png`（静止态）、
  `r326-02-swipe-next-hint.png`（左滑中：内容左移 + 右上角「下一首」）、
  `r326-03-swipe-prev-hint.png`（右滑中：内容右移 + 「上一首」）。

## 五、诚实缺口

- 只在 AVD 1920×1080 上实测；首页卡坐标来自实测，换分辨率/换卡片布局时靠相对命中区
  `hits["musicCard"]` 自动适配，没有再在别的分辨率上跑过。
- 首页音乐卡原本长按 = 拖到任意位置摆放；本轮没有改这条判定，只是在**横滑成立时**把它收回。
  慢速起手（>500ms 不移动）会先看到卡被「拎起」再被收回，属正常时序。
- 用户说的是「首页卡 + Dock 音乐控件」，**导航页**（第二页）右侧的大音乐卡没有加滑动手势。
- 阈值/阻尼（24px / 1.5 / 40px / 0.4）是拍定值，靠 `MusicCardSwipeTest` 钉住；
  真车手感要调只改 `MusicCardSwipe` 四个常量，不牵动手势代码。
- 本轮未提交 git（工作树里还有与本次无关的未跟踪文件，未动）。
