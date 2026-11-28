# 第三百二十二轮：卡片透明度下限 20% → 0%

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`。

## 一、背景（用户要求）

> 把桌面卡片的透明度限制从 20% 调整到 0% 吧。

「卡片透明度」是设置页「桌面卡片（s08）」左栏第一条滑杆，值域原本是 `20..100`：
`core/CardStyle.kt` 的 `MIN_OPACITY = 20`，注释写的是「再低就看不出卡片了」。
用户要求放开到 0 —— 卡面完全透明，只留 1px 描边和卡内内容，壁纸整片透出来。

## 二、改动

| 文件 | 改动 |
| --- | --- |
| `core/CardStyle.kt` | `MIN_OPACITY = 20` → `0`，注释改成「0 = 卡面全透明，只剩描边与内容」并标注本轮；`clampOpacity()` 逻辑不变（`coerceIn(0, 100)`） |
| `core/Prefs.kt` | `cardOpacity` 的 KDoc 值域 `20..100` → `0..100`（getter/setter 本来就都走 `clampOpacity`，无需改逻辑） |
| `core/CardStyleTest.kt` | 「越界输入被夹回」补 `clampOpacity(0) == 0`、`MIN_OPACITY == 0`、负数仍夹回 0 |
| `ui/CardStyleSettingsTest.kt` | 滑杆 progress 换算跟着改：`(60-20)/5 = 8` → `60/5 = 12`（`sliderRow` 的 `value = progress*step + min`） |

滑杆本身不用动：`sliderRow("卡片透明度", …, MIN_OPACITY, MAX_OPACITY, "%", 5)`，
`max - min = 100` 仍能被步长 5 整除，0/5/…/100 一档不少。
「卡片风格」的预览与桌面都是走 `CardStyle.apply()` 按比例缩放 alpha，
`opacity = 0` 时三层面（卡面 / surfaceStrong / surfaceSoft）alpha 归 0，描边不跟着变（既有一致行为）。

## 三、实测（AVD 5572）

1. `assembleSystem` 出包 → `adb install -r -d` → `force-stop` + HOME 冷启动桌面；
2. 打开设置 → 侧栏「布局与显示 → 桌面卡片」：滑杆读数原本是 `20%`（旧下限卡住）；
3. 点滑杆最左端，读数变 `0%`，日志：

```
设置变更 key=card_opacity name=卡片透明度 from=20 to=0
卡片风格已应用 opacity=0 color=#000000 radius=24
```

   ⇒ 旧版本拖不到 0，本轮能一路拖到底，且即时生效（`设置已应用`）。
4. 关掉设置回桌面截图，对比 0% 与 20% 同一张默认渐变壁纸下的卡内像素（续航卡内空白处）：
   20% 时卡内是偏白填充（如 `235,242,244`），0% 时卡内颜色塌成与卡外壁纸一致（`189,218,239`）
   ⇒ 卡面填充确实整片消失，只剩描边与内容。
5. 测完把滑杆拖回 `100%`（默认值），日志 `from=0 to=100`，桌面恢复原观感。

单测：`CardStyleTest` / `CardStyleSettingsTest` / `CardStylePreviewRenderTest` 全绿；
全量 `testSystemUnitTest`：**2961 例 / 0 失败 / 0 错误 / 0 跳过**（BUILD SUCCESSFUL）。

## 四、诚实缺口

- **只改了卡片（桌面卡片面 + 卡内两层面）**，Dock / 导航栏 / 画中画分隔条那些「玻璃」层的透明度不走这个滑杆，不受影响。
- `opacity = 0` 是可读性最差的一档（卡面全透明，只剩内容压在壁纸上）；这是用户明确要的档位，没有再加防抖/自动回弹。
- 设置页「预览」小卡在 0% 下看不出差别（预览里的卡是画在壁纸缩略图上的同色系填充，肉眼分辨度低），
  以桌面实机截图与像素对比为准。
