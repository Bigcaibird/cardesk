# 第三百二十三轮：Dock 栏透明度并入「卡片透明度」控制

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`。

## 一、背景（用户要求）

> 把 dock 栏的透明度也归入到这个透明度控制里，现在只有部分控件被控制了。

「卡片透明度」滑杆（设置页「桌面卡片」左栏第一条，`core/CardStyle.kt`）此前只缩放
`surface / surfaceStrong / surfaceSoft` 三层面 —— 也就是说：Dock 里的**媒体卡、温度胶囊、
图标底**跟着变，而 **Dock 底栏那条玻璃背板不变**（那是另一套 token），Dock 看上去就“只透明了一半”。

## 二、根因

`app/src/main/java/com/cardesk/launcher/ui/shell/DockBarView.kt:503 drawBackdrop()` 画底栏背板：
`Glass.card(canvas, rect, 0f, Skin.NAV_BG, …)`，而 `Skin.NAV_BG = pal.dock`（`core/Skin.kt:45`）。
`Palette.dock` 是主题自带的半透明色（日间 `0xBAFFFFFF`，夜间 `0xB3161B22`），
`CardStyle.apply()` 从来没碰过它 ⇒ 底栏与滑杆无关。
`Glass.card()` 的画法是「模糊壁纸底 + 一层 fill 色 + sheen + 1px 描边」，
所以缩放 `dock` 的 alpha 就等于让底栏从“主题色玻璃”退到“只剩模糊壁纸”。

## 三、改动

| 文件 | 改动 |
| --- | --- |
| `core/CardStyle.kt` | `apply()` 里连同 `dock` 一起缩放 alpha：`dock = scaleAlpha(base.dock, scale)`；KDoc 增加「第三百二十三轮：底栏也归这个滑杆管」 |
| `ui/shell/DockBarView.kt` | companion 新增 `invalidateAll()`：遍历 `live` 弱引用实例逐个 `invalidate()` |
| `ui/shell/NavSlotBarView.kt` | companion 新增同款 `invalidateAll()` |
| `ui/LauncherView.kt` | `applyCardStyle()` 在 `Skin.apply(pal)` 之后调 `DockBarView.invalidateAll()` + `NavSlotBarView.invalidateAll()` |
| `core/CardStyleTest.kt` | 新增「底栏也随透明度缩放」：100% 原样 / 50% alpha 折半且 RGB 不变 / 0% alpha=0 / 自选卡片色不染底栏 / 日间 0% 同样归零 |

为什么要 `invalidateAll()`：底栏是 `GlobalDockService` 悬浮窗里那个 `DockBarView` 实例，
它的 display list 不会因为设置页里的 View 重绘而自动重录，必须显式 `invalidate()` 才会用新的 `NAV_BG` 重画。
桌面自己那条 `DockBarView`（全局 Dock 接管时是 GONE）同理，两个实例一次覆盖。

色相不跟着卡片色走：`dock` 只缩放 alpha、RGB 保持主题色，
「卡片颜色」依旧只染卡面，不把底栏染成用户选的颜色。

## 四、实测（AVD 5572）

1. `assembleSystem` 出包 → `install -r -d` → `force-stop` + HOME 冷启动桌面；
2. 设置 → 侧栏「布局与显示 → 桌面卡片」→ 透明度滑杆，分别拖到 **0% / 55% / 100%**，
   日志确认滑杆链路正常：

```
设置变更 key=card_opacity name=卡片透明度 from=100 to=0
卡片风格已应用 opacity=0 color=#000000 radius=24
设置变更 key=card_opacity name=卡片透明度 from=0 to=55
设置变更 key=card_opacity name=卡片透明度 from=55 to=100
```

3. Dock 条（设备坐标 y=968..1080）同一块空白区域的像素均值：

| 滑杆 | Dock 条均值 (RGB) | 观感 |
| --- | --- | --- |
| 0% | `[221.1, 186.8, 181.4]` | 主题色填充完全退掉，模糊壁纸整片透出 |
| 55% | `[233.5, 214.8, 211.8]` | 半透，壁纸与玻璃各半 |
| 100% | `[243.6, 237.9, 237.1]` | 与改动前一致（75% 白玻璃） |

   0% vs 100% 整条 Dock 的 mean abs diff = **97.9/255**，55% 落在两者中间（44.06）
   ⇒ 底栏确实跟着滑杆连续变化（截图 `emu-verify/shots-r323/`，对比图 `r323-04-dock-compare.png`）。
4. 验证完成后把滑杆恢复 `100%`；`logcat -b crash` 0 行，无 `FATAL EXCEPTION`。

单测：`CardStyleTest` 9 例全绿；全量 `testSystemUnitTest`：**2962 例 / 0 失败 / 0 错误 / 0 跳过**。

## 五、诚实缺口

- 底栏 0% 时露出来的是**模糊壁纸**（`Glass.card` 的模糊底），不是“直接看到后面的应用画面”：
  全局 Dock 悬浮窗本身没有「实时截取下层应用」的通道，这一层没做（做的话要每个 frame 截屏，太贵）。
- `GlobalDockService` 悬浮窗 root 的 `OPAQUE_BAR_COLOR`（`0xFF162E2C`）仍是实色，
  只有在 Glass 模糊底缺失（比如壁纸还没准备好）时才会露出来，正常路径看不到；本轮没动它。
- 导航栏（`NavSlotBarView`，导航页底部那条）用的是同一个 `NAV_BG`，所以也一起被这个滑杆带着变 ——
  用户说的是 Dock，但两者共用 token，行为一致，未再拆成两个开关。
- 顶部状态栏（`StatusBarView`）没有玻璃背板，不受影响；画中画分隔条 / 设置浮层等其它玻璃层走的是
  `surfaceStrong/surfaceSoft`，仍是原来那条“全 UI 玻璃层总闸”的连带效果（第 322 轮已记录）。
