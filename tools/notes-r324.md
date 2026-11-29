# 第三百二十四轮：日间首页键（Dock 高亮键）被深色壁纸糊成黑块

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`。

## 一、问题（用户反馈）

> 怎么日渐模式的 home 键变成黑色的了？图里这个样式才是正常的样式。

预期样式：首页键是一块**薄荷色实心底 + 深青房子图标**（画板设计稿里的强调色底）。
实测（日间主题）：这块底变成**深灰蓝近黑**，只有房子图标还是青的，跟底栏其它浅色玻璃键完全不搭。

## 二、根因

`app/src/main/java/com/cardesk/launcher/ui/shell/DockBarView.kt:558 drawHome()`：

```kotlin
Glass.card(canvas, tile, HOME_RADIUS, if (active) Skin.ACCENT_SOFT else Skin.surfaceStrong, …)
```

`Glass.card()` 的画法是「**模糊壁纸底** + 一层 fill 色 + sheen + 描边」。
首页键激活态用的 fill 是 `Skin.ACCENT_SOFT` —— 日间只有 **12%** 的强调色（`0x1F00857E`），
几乎完全依赖底下那层模糊壁纸：**壁纸深 ⇒ 整块底就黑**。
我们的默认壁纸在底栏那一带正好是深色山体，于是薄荷底被糊成了黑块。

（第 2.0.1 轮加了 `offsetY = dockGlassOffsetY()` 让玻璃对齐真实屏幕位置后，
底栏这一带采到的就是壁纸**真实的下缘**（深色山体）；此前采样位置偏上、恰好落在浅色天空，
所以更早的版本看起来是浅的 —— 这就是「以前正常、后来变黑」的由来。
但按真实位置采样本身是对的，不该回退；错的是「强调色底不该让壁纸透上来」。）

## 三、改动

| 文件 | 改动 |
| --- | --- |
| `core/Skin.kt` | 新增 token `ACCENT_SOFT_TILE` = `ACCENT_SOFT` 按 src-over 叠在 `surfaceStrong` 上的合成色（新增私有 `compositeOver(top, bottom)`，按 alpha 加权，不是简单 lerp）；`apply()` 里随主题 / 卡片透明度重算 |
| `ui/shell/DockBarView.kt` | 首页键激活态、应用键抽屉打开时的底块，fill 从 `Skin.ACCENT_SOFT` 换成 `Skin.ACCENT_SOFT_TILE` |
| `core/AccentSoftTileTest.kt`（新） | 日间：实（alpha ≥ 0xC0）、浅（R ≥ 190）、偏青绿（G/B 明显高于 R）；夜间：实且暗（G ≤ 110）；卡片透明度 0% 时只剩强调色自身那点淡染、100% 时回到合成本色 |

为什么这样改而不是「把壁纸提亮」：底块的颜色语义是**强调色**，不该随壁纸明暗漂移；
叠一层 `surfaceStrong`（玻璃面，日间 86% 白 / 夜间 80% 墨）正好等于画板里的「实心强调底」，
并且和底栏其它键共用同一层面，日夜两套都自洽。

现有 `CardStyle.apply()` 会缩放 `surfaceStrong` 的 alpha，所以这块底也自然跟着
「卡片透明度」滑杆走（0% 时玻璃面退掉，只剩强调色本身的淡染）。

## 四、实测（AVD 5572）

首页键底的像素采样（避开房子图标笔画，取 tile 内 30 点的均值）：

| 状态 | 采样均值 RGB | 观感 |
| --- | --- | --- |
| 改前 · 日间 | `[59, 82, 90]` | 深灰蓝近黑 ⇒ 用户报的「黑块」 |
| 改后 · 日间 | `[217, 236, 238]` | 薄荷浅底 + 深青房子，与画板一致 |
| 改后 · 夜间 | `[29, 63, 69]` | 深青实心底 + 亮青房子（夜间本来就该是暗底） |

夜间态是把偏好临时改成「跟随时间 + 当前时刻落在夜间」跑出来的，测完已把 `cardesk.xml`
还原成原样（日间主题）。`logcat` 里 cardesk 自身 0 条 FATAL。

顺带发现（未修，记在这里）：launcher 被 `am force-stop` 时虚拟屏直接销毁，
若承载应用当时还挂在那个虚拟屏上，**承载应用自身**会在 `ViewRootImpl.onMovedToDisplay`
里 NPE 崩一次（framework 侧老 bug，不是 cardesk 崩）。正常路径（回首页 / 切页）不会走到这里。

单测：全量 `testSystemUnitTest` **2965 例 / 0 失败 / 0 错误 / 0 跳过**。

## 五、诚实缺口

- 只修了「强调色块状底」这一处（首页键激活态、应用键抽屉打开）。其它直接压在壁纸上的
  强调色元素（场景页的 chip）不受影响，也没必要改 —— 它们本来就画在卡片上。
- 高亮底的最终明度仍受 `CardStyle` 透明度影响（用户拉到 0% 时会淡到几乎看不见）。
  这是「跟卡片透明度共用一档」的一致行为，没有单独给它设下限。
- 夜间态是用偏好注入的方式验证的（没有走设置页 UI 一步步点），因为设置页切夜间要先开同步再选时段。
