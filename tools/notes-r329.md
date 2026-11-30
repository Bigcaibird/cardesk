# 第三百二十九轮：Dock 音乐卡去掉上下曲，只留一枚放大的播放暂停键

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，1920×1080）。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`（BUILD SUCCESSFUL），
`install -r -d` 装机后 `force-stop` + `am start` 冷起桌面；
单测：`testSystemUnitTest --offline` 全量 **2984 / 0 / 0**。
包名 `com.ecarx.cardesk`。

## 一、需求

用户（第 329 轮）：
> cardesk dock 栏的音乐卡片去掉上下曲切换只保留一个播放暂停按钮，适当放大播放暂停按钮。

第一版把这枚键放大到 Ø56 后，用户追加：
> 播放按钮再往左一点，并且再放大一点。

第二版把**整个圆**放大到 Ø64 后，用户再次澄清：
> 我的意思是圆环大小不用动，只放大圆环内的图标。

最终形态：Dock 底部一体化控制栏里的媒体胶囊，右侧只留一枚 **Ø64 的播放暂停键**
（原点距右 48 → **58**，即向左挪 10px），**圆径保持 Ø64、圆内图标放大到占直径 50%**
（圆径 40% → 50%，三角高 32 / 竖条高 32），原来是「上一首 / 播放暂停 / 下一首」三枚键。

## 二、改动

唯一改动文件：`app/src/main/java/com/cardesk/launcher/ui/shell/DockBarView.kt`。

1. **删掉两枚切歌键的图形与命中区**：`hit["mediaNext"]` / `hit["mediaPrev"]` 与
   `skipIcon(canvas, cx, cy, next)` 整个函数删除；canvas 上不再画两侧的三角+竖条。
2. **播放暂停键两轮放大**：`PLAY_BTN` 40 → 56 → **64**（72 高的胶囊上下各留 4，
   视觉上顶到胶囊内缘，是整条 Dock 里最大的一枚键）。
3. **圆内图标单独放大（第三版）**：圆径保持 Ø64 不动，圆内图标由占直径 40% 放大到 **50%**——
   暂停态两根竖条「条高 32 / 条宽 9.6 / 间距 4 / 圆角 3.4」
   （`RectF(playCx-11.6, cy-16, playCx-2, cy+16)`、`RectF(playCx+2, cy-16, playCx+11.6, cy+16)`）；
   播放三角「高 32 / 宽 28」，顶点右移 2px 做视觉居中
   （`moveTo(playCx-10, cy-16) → lineTo(playCx+18, cy) → lineTo(playCx-10, cy+16)`）。
4. **位置从右边缘反推并左移**：`MEDIA_PLAY_FROM_RIGHT` 48 → **58**，
   圆心距胶囊右边缘 58、半径 32 ⇒ 圆右缘距卡右 **26**（封面左侧留白是 8，右侧更松）。
5. **文本区**：`textW = (left + w - MEDIA_PLAY_FROM_RIGHT - PLAY_BTN / 2f - MEDIA_TEXT_END_GAP) - textLeft`，
   `MEDIA_TEXT_END_GAP = 20f`；1920 宽下文本区由原三键版约 128px → **164px**
   （封面 8+56+16=80，右侧让出 58+32+20=110，卡宽 354）。
6. **进度线在播放键前收住**：Ø64 的圆下缘离卡底只剩 4px，原「画满整卡宽」的 3px
   进度线会从圆的下缘穿过去（进度 >72% 时可见），所以右端改为
   `left + w - MEDIA_PLAY_FROM_RIGHT - PLAY_BTN / 2f - MEDIA_TEXT_END_GAP`，在按钮左侧 20px 收住。
7. **命中区按按钮直径取**：`val playHalf = maxOf(PLAY_BTN, HIT_MIN) / 2f`，
   圆面全可点（Ø64 > HIT_MIN=56；第一版 Ø56 恰好相等）。
8. **触控分支收敛**：`ACTION_DOWN` / `ACTION_UP` 的 key 判定只留 `hit["play"]` 优先 +
   `else firstOrNull`；删除 `mediaNext` / `mediaPrev` 的两处点击分支、
   `keyLabel` 两处文案、`when(key)` 两处回调。滑动布防条件由 `key == "media"` 改为
   `key == "media" || key == "play"`（从播放键起手横滑仍然只切歌、不误触播放暂停）。
9. **保留左右滑动切歌**（第 326 轮刚加的手势，用户没说要删）：`onMediaNext` / `onMediaPrev`
   两个回调和 `MusicCardSwipe` 判定一律不动，只是不再有可见按钮。
10. 删掉不再使用的常量 `MEDIA_NEXT_FROM_RIGHT = 30f` / `MEDIA_PREV_FROM_RIGHT = 106f` /
   `MEDIA_SKIP_FROM_RIGHT = 124f`；`core/DockMediaLayout.kt`（旧三键布局，仅 `DockLayout`
   宽度夹取与 `DockMediaLayoutTest` 引用）**没有动**，它已不参与任何绘制。

## 三、实测（AVD 5572）

坐标（1920×1080 实测，像素采样自截图）：媒体胶囊 `x 424..778 / y 988..1060`（高 72），
播放键圆心 **(720, 1024)**、Ø64（`x 688..752`），圆右缘距卡右 26；标题起点 x≈502，文本区右边界 x≈668。

| # | 动作 | 结果 |
|---|---|---|
| 1 | 冷起桌面截图 | 卡内只剩封面 + 标题/副标题 + 右侧一枚 Ø64 播放/暂停键；两侧旧切歌图标**完全消失** |
| 2 | 点播放键中心 `(720,1024)` | `[EVT] Dock 按键点击 key=play label=播放键 playing=true` → 进度推送 `playing=false`，图标由两根竖条翻成播放三角 ✅ |
| 3 | 点圆的**左缘** `(694,1024)`（离圆心 26px） | 同样命中 `key=play` → `playing=false`，证明放大后的圆面都算命中区 ✅ |
| 4 | 点原来「上一首」的位置 `(660,1024)` | 不再切歌：`[EVT] Dock 按键点击 key=media` → `Dock 媒体卡：拉起当前音乐 App`（卡体点击的既有行为）✅ |
| 5 | 卡体左滑 `560→360, y=1024`（220ms） | `[EVT] Dock 媒体卡滑动切歌 dir=next` → `切歌指令：下一首` → `切歌（用户指令）` ✅（左右滑动切歌保留） |
| 6 | 第三版点播放键 `(720,1024)` 两次 | `key=play playing=true` → 竖条（图标 50%）→ 再点 `playing=false` → 播放三角（图标 50%），翻转正常 ✅ |
| 7 | 第三版卡体左滑 `560→380, y=1024`（220ms） | `[EVT] Dock 媒体卡滑动切歌 dir=next` → `切歌（用户指令）` ✅（图标放大不影响手势） |
| 8 | crash 缓冲 `FATAL EXCEPTION` 计数 | **0**；cardesk 进程 pid 全程不变 ✅ |
| 9 | `dumpsys window` 前台焦点 | `com.ecarx.cardesk/com.cardesk.launcher.MainActivity` ✅ |

截图（`emu-verify/shots-r329/`）：

- `before-dock-music.png` / `before-playbtns-zoom.png`：改前三键（play 中心≈710，Ø40）；
- `after-01-play.png` / `after-01-dock-crop.png` / `after-01-playbtn-zoom.png`：第一版 Ø56、播放态；
- `after-02-pause.png` / `after-02-dock-crop.png`：第一版暂停态（播放三角）；
- `after-03-playing-pauseicon.png` / `after-03-pausebars-zoom.png`：第一版播放中（两根竖条）；
- `after-04-home-final.png` / `after-04-dock-zoom.png`：第一版回桌面最终态；
- `after-06-bigger-play.png` / `after-06-dock-crop.png` / `after-06-playbtn-zoom.png`：**最终版** Ø64 / 距右 58，播放中（两根竖条）；
- `after-07-paused-bigger.png` / `after-07-dock-crop.png` / `after-07-playbtn-zoom.png`：第二版暂停态（播放三角）；
- `after-09-icon-bigger.png` / `after-09-dock-crop.png` / `after-09-playbtn-zoom.png`：**最终版**播放中（图标 50%，两根竖条）；
- `after-10-icon-paused.png` / `after-10-dock-crop.png` / `after-10-playbtn-zoom.png`：**最终版**暂停态（图标 50%，播放三角）。

像素核对（最终版）：row 1024 的两根暂停竖条分别落在 `x 708..716`、`x 722..730`
（条宽 9~10 / 间距 5，圆心 720 与设计值一致），竖条纵向 `y 1009..1038`（高 30~32，中心 1024）；
播放三角横向 `x 710..735`（宽 26~28）、高 32。圆径仍是 Ø64（`x 688..752`），
即本轮只放大图标、没有动圆。进度线 3px 在 `y 1055..1057`，右端收在按钮左侧 20px，
实测只画到 `x 432..538`（进度约 45%），与 Ø64 圆不相交。圆内底色 (27,32,42)、
图标 (218,224,229)，与改前同一套 `Skin.surfaceStrong` + `Skin.TEXT` 配色，
说明只是放大、换位置，没有换视觉语言。

## 四、诚实缺口

- 只在 1920×1080 车机 AVD 上实测；Dock 槽位宽度固定 354（`DockOrder.widthOf(ITEM_MEDIA)`），
  换分辨率时文本区宽度不变，只有左右留白按比例缩放。
- 文案里写的「白色实心圆」是浅色主题下的样子；车机当前是深色主题，圆是深色玻璃
  （`surfaceStrong`）+ 浅色图标，与改前三枚键同一套配色。
- Ø64 已接近胶囊内高的极限（上下各 4px），再往上加就必须加高胶囊或改成悬浮出边，
  第二轮按「再放大一点」停在 64；第三轮用户澄清后圆径保持不变，只把圆内图标放大到占直径 50%，
  图标再大就会贴到圆边（50% 已接近「圆内图标」的常规上限）。
- 进度线为了避开大圆，右端不再画到胶囊右缘（这是本轮唯一附带的外观改动，
  不改的话进度 >72% 时会有一条绿线从圆的下缘穿过去）。
- 原来两枚切歌键的位置现在并入媒体卡本体：点那里会像点卡体一样拉起音乐 App，
  不再有切歌动作 —— 这是「只留一个键」的必然结果，已在用例 4 里确认。
- 本轮未提交 git、未动版本号/发布清单（工作树里仍有前几轮未提交的改动，未触碰）。
