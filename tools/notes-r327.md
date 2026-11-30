# 第三百二十七轮：桌面「快捷应用」卡片改成默认全屏打开

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，冷启动），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`（全量 2980 / 0 / 0）。
背景：桌面底部「快捷应用」卡片（4 槽位）的点击，从首次公开提交起就是「**先试浮窗、失败才全屏**」
（`if (!showFloat(pkg, label)) launchFullscreen(pkg, label)`）。卡片是「像 App 图标一样点一下就用」的入口，
点一下却弹一个小窗、还要再点最大化，多一步。用户要求改成默认全屏。

## 一、需求（用户原话）

> 把快捷应用卡片里应用的默认打开方式改成全屏打开。

## 二、方案

只改**这一处入口**：`ScenePage.onOpenApp` 的接线从「浮窗优先」换成直接 `launchFullscreen`。

- 「浮窗」能力不删：抽屉右上角的「全屏打开 / 小窗打开」两态仍在（`小窗打开` 时点应用还是浮窗），
  Dock 快捷应用槽位本来就 `startActivity` 全屏；
- `launchFullscreen()` 自己会处理副作用：写 `lastAppPkg`、取消该包的画中画搬移守护
  （`HostTaskMigration.cancel`）、关掉同包浮窗（`floatLayer.closeForFullscreen`）、
  `FLAG_ACTIVITY_NEW_TASK` 起启动页、失败 toast；
- 没有新增设置项，也没有改 `showFloat` / `launchFullscreen` 内部逻辑。

## 三、改动

`app/src/main/java/com/cardesk/launcher/ui/LauncherView.kt`（首页 `ScenePage` 的回调绑定处）：

```kotlin
// 第三百二十七轮：桌面「快捷应用」卡片的点击改成**默认全屏打开**（用户要求）。
//
// 以前这里是「先试浮窗、失败才全屏」：点快捷应用却弹出一个小窗，
// 对卡片这种「像 App 图标一样点一下就用」的入口来说反而多一步（还要再点最大化）。
// 现在直接全屏；浮窗仍可从 Dock / 抽屉的小窗入口打开，能力没删。
onOpenApp = { pkg, label ->
    launchFullscreen(pkg, label)
}
```

其它入口未动（代码核对）：

| 入口 | 位置 | 行为（未改） |
|---|---|---|
| 应用抽屉 | `LauncherView.createDrawerPage()` 的 `onOpenApp(pkg, name, mini)` | 「全屏打开 / 小窗打开」分段开关，按用户选择走 `startActivity` / `showFloat` |
| Dock 快捷应用槽位 | `launchQuickApp(pkg)` | 一直就是 `startActivity` 全屏 |
| 最近任务 | `RecentTasksPage.onOpenApp` | 走 `RecentTasks.open` |

## 四、实测（AVD 5572，code 4369 本地构建档）

卡片屏幕范围 ≈`x 364..658 / y 806..950`，四个图标中心 `y≈870`：
第 1 槽 `(396,870)`、第 2 槽 `(468,870)`、第 3 槽 `(538,870)`、第 4 槽 `(608,870)`。

**改前基线**（旧逻辑）：点第 1 槽 → `CarDesk/Float: 浮窗承载 Activity … mode=embedded`、
`[EVT] 浮窗打开 … embedded=true count=1 x=28 y=202`，`mCurrentFocus` 仍是 cardesk ⇒ 确认是浮窗。

**改后**（四个槽位逐一验）：

| 槽位 | 日志 | 焦点窗口 |
|---|---|---|
| 1 | `[EVT] 全屏启动应用 pkg=… label=…` + `全屏联动：关闭同包浮窗 count=0` | 目标 App 的 Activity |
| 2 | 同上 | 目标 App 的 Activity |
| 3 | 同上 | 目标 App 的 Activity |
| 4 | 同上 | 目标 App 的 Activity |

- 四个槽位都**没有**任何 `浮窗打开` 日志，`mCurrentFocus` 都从 `com.ecarx.cardesk/...MainActivity`
  切到目标 App 的 Activity ⇒ 默认全屏成立。
- **浮窗能力回归**：抽屉切「小窗打开」→ 点应用 → `[EVT] 抽屉启动方式切换 mode=mini`、
  `[EVT] 抽屉选中应用 … mode=mini`、`[EVT] 浮窗打开 … embedded=true`，
  `mCurrentFocus` 仍是 cardesk（浮窗层）⇒ 浮窗没被改坏。
- `logcat -b crash` 的 `FATAL EXCEPTION` 计数 **0**。
- 截图：`emu-verify/shots-r327/r327-01-quickapps-card.png`（首页「快捷应用」卡片）、
  `r327-02-quickapp-fullscreen.png`（点第 1 槽后全屏打开的目标 App）。

## 五、诚实缺口

- 只改了桌面「快捷应用」**卡片**这一个入口。抽屉仍保留「全屏 / 小窗」两态（用户没要求改），
  所以从抽屉「小窗打开」进去仍是浮窗 —— 这是有意保留的能力，不是漏改。
- 四个槽位都用同一套接线，本轮逐个点过一遍；但槽位内容随用户配置变化，
  没有对「非车机自带启动页 / 无启动入口」的包做回归（`launchFullscreen` 里本来就有
  `getLaunchIntentForPackage == null` 的 toast 分支，逻辑未改）。
- 本轮未提交 git。
