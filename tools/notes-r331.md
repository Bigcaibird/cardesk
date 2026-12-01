# 第三百三十一轮：车况卡车体边界按帧扫像素（BUG-20261201-01 定位到的主线程热点）

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，1920×1080）。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`（BUILD SUCCESSFUL），
`adb install -r -d` 装机（versionCode 4371）后 `am start` 冷起桌面；
单测：`testSystemUnitTest --offline` 全量 **2998 条 / 0 失败**（含本轮新增 1 条）。
包名 `com.ecarx.cardesk`。

## 一、需求

用户（本轮）：

> @qq-bug-intake/待处理Bug清单.xlsx 尝试定位复现处理一下P1bug

台账里的 P1 是 **BUG-20261201-01**：桌面 Dock 开沉浸后切回原生 Dock，
从屏幕边缘划出系统原生 Dock 栏、再把原生导航栏划下去，桌面 Dock 变得**非常卡**，
且随后**好几分钟内点击 Dock 图标都没有反应**（车型 820A-753，无日志包）。

## 二、复现结果：本机 AVD **没能复现**这条现象

按报告里的四步，在 `emulator-5572` 上把能想到的配置都跑了一遍（明细见
`analysis/findings/47-bug-20261201-01-dock-lag.md`）：全局 Dock 开/关、
`hideHomeDock` 开/关、`policy_control` 带 `immersive.navigation=<音乐应用>` 与
`immersive.navigation=com.ecarx.cardesk`、沉浸音乐应用进/出、CarDesk 设为 HOME 后
真按 HOME 键回桌面、还原生栏划出/划回、还原生栏残留可见等等 ——
**Dock 每次都照常响应**（`Dock 按键点击` 日志逐条命中，`dumpsys gfxinfo` 无停顿）。

`dumpsys window` 也确认我们画的 2024 `TYPE_NAVIGATION_BAR_PANEL` 在
`[0,968][1920,112]`，系统 `CarNavigationBar` 同一位置上但 `isReadyForDisplay()=false`；
原生栏被划出时是**瞬时态**（几秒后自己收回），我们这层一直盖在上面 ——
两种配置下用户都摸不到原生栏（这是第 325 轮之后的既定行为）。

## 三、根因（本轮真正找到的东西）：车况卡**每帧**逐像素 `getPixel`

现象虽然没复现，但把「卡」这一半抓到了：**主线程上有个每帧都在跑的热点**。

`/system/anr/trace_00`（`kill -3` 抓的主线程栈）直接指着它：

```
at android.graphics.Bitmap.getPixel(Bitmap.java:1726)
at com.cardesk.launcher.core.car3d.Car3dPainter$Scene.opaqueBounds(Car3dPainter.kt:216)
at com.cardesk.launcher.core.car3d.Car3dPainter$Scene.paint(Car3dPainter.kt:197)
at com.cardesk.launcher.ui.pages.ScenePage.drawCarStatusCard(ScenePage.kt:3935)
at com.cardesk.launcher.ui.pages.ScenePage.onDraw(ScenePage.kt:1252)
```

`opaqueBounds()` 为了算「车体实心像素外接框」（胎压胶囊要浮在车体四角但不贴车），
对整张 251×448 的车模图做了**双层循环 + `getPixel`**＝ **11 万次 JNI/帧**，
而它是 `paint()` 里**每帧**都调的（结果只与位图本身有关，本来一张图扫一次就够）。

叠上「播放音乐时整窗 55fps 重绘」，就是每秒 600 万次 `getPixel` 全压在主线程上：

| 状态（旧包） | `dumpsys gfxinfo` 帧率 |
|---|---|
| 暂停播放 | **1.5 fps**（1Hz 卡片重绘，符合设计） |
| 播放中 | **55 fps**（音乐卡/歌词滚动，整窗重绘） |

`dumpsys gfxinfo` 旧包（播放中，长时间累计）：`11801 帧 / 76.58% janky / p50 21ms / p90 29ms / p99 42ms`，
车况卡上的这 11 万次 `getPixel` 就是 p50 里的主要那一块。
820A 上 CPU 更慢、图更大，这段只会更贵 —— 与报告里「桌面非常卡」是同一种表现。

## 四、改动

`app/src/main/java/com/cardesk/launcher/core/car3d/Car3dPainter.kt`

1. 新增 `pixelBounds(bmp)`：`getPixels()` **整张读一次**（1 次 JNI）+ 纯 Java 扫 alpha≥200，
   返回**位图像素坐标**的外接框。
2. 结果按位图缓存（`WeakHashMap<Bitmap, RectF>`，`Bitmap.equals` 是同一性；
   全透明的图存哨兵 `EMPTY_BOUNDS`），与 `Car3dAssets.closedBoundsNorm` 同一条思路。
3. `opaqueBounds()` 只剩「查缓存 + 4 次乘加」，把像素框映射到画布坐标，语义**逐字不变**
   （`maxX+1` 的右/下开区间、`dst` 的偏移与缩放都没动）。

`app/src/test/java/com/cardesk/launcher/core/car3d/Car3dPaintTest.kt`
新增「车体实心外接框命中缓存且随槽位平移」：同图两次绘制边界**完全相等**且画面逐像素一致、
槽位右移 100px/下移 50px 时边界跟着平移且宽度不变。

## 五、验证（同一台 AVD、同一状态、同一 10s 窗口，A/B 换包对比）

| | 旧包（`dist/CarDesk-platform-ecarx-cardesk-4371-preview.apk`） | 新包 |
|---|---|---|
| 帧数 | 330 | 331 |
| janky | **52.42%** | **17.22%** |
| p50 | **17 ms** | **9 ms** |
| p90 | 40 ms | 32 ms |
| p99 | 44 ms | 36 ms |
| `top` 里 cardesk | 34.6% | 30.7% |

- 画面回归：旧包/新包各截一张（同为播放态），**车况卡区域（含车模与四个胎压胶囊）逐像素 0 差异**，
  只有歌词/音乐卡区域不同（那是播放进度本身在变）。
- Dock 交互：`input tap` 连点 apps / split / 360 / media 四个键，`Dock 按键点击` 日志逐条命中，
  `FATAL EXCEPTION` 计数 **0**。
- 单测：全量 **2998 / 0 / 0**。

## 六、诚实缺口

- **BUG-20261201-01 的现场现象没有复现**，所以本轮的结论是「抓到一个确实存在、
  而且方向对得上的主线程每帧热点并修掉」，**不等于**「那条 P1 已修」。
  真要判定，需要报告人补一个日志诊断包（设置页导出），并在卡顿发生时
  `dumpsys gfxinfo com.ecarx.cardesk` + 主线程栈（`kill -3`）——单上目前没有附件。
- 没做的事：`getPixel` 之外，「播放中整窗 55fps 重绘」本身也没动
  （歌词滚动/音乐卡是设计如此，只是现在每帧代价降下来了）；如果要再省，
  可以把动画部分做成独立图层或降到 30fps —— 需要先量 820A 实车上的帧率再决定。
- 版本号未动（本轮没出包）：`versionCode` 仍是 4371，`dist/` 里没有新产物。
