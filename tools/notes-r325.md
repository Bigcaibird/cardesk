# 第三百二十五轮：从沉浸 App 回桌面后，全局 Dock 卡在收起态 24px

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，冷启动），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`（全量 2970 / 0 / 0）。
背景：诊断包 `cardesk-logs-20261129-094229.zip` 的完整分析见 `analysis/findings/43-diag-20261129-armrest-playpause-dock.md`；
本轮只修**问题 2（Dock 栏异常）**，问题 1（扶手箱播放/暂停键）按用户要求继续只分析、不动代码。

## 一、问题（用户反馈）

> 用户反馈：扶手箱暂停播放按钮无法控制音乐播放与暂停，**且 dock 栏有异常**。

诊断包里 `dumpsys window` 的实测（抓包时桌面在前台）：

```
Window #2 CarDesk 全局 Dock: mFrame=[0,1056][1920,1080]      ← 只有 24px 高
Window #3 CarNavigationBar:  mFrame=[0,968][1920,1080]       ← 原车导航栏 112px
```

即：底部 112px 的预留带里，**只有最下面 24px 是 CarDesk 的全局 Dock**，上面 88px 露出的是原车
`CarNavigationBar` —— 用户看到的就是「Dock 栏只剩一条、上面还叠着原车栏」。

## 二、根因

`app/src/main/java/com/cardesk/launcher/core/dock/GlobalDockService.kt`，旧 `applyDockVisible()`：

```kotlin
val wasCollapsed = collapsed
cancelCollapse()
collapsed = false                                    // ← 无条件清零
if (wasCollapsed && visible) applyGeometry()         // ← 只有这一帧还记得收起态才还原几何
view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
```

收起态是**窗口几何**（`lp.height=24`、`lp.y=h-24`），不是显示状态。隐藏路径把 `collapsed` 清零后，
几何没还、状态也丢了。触发序列（第 204/205 轮设计的沉浸让位逻辑）：

```
沉浸白名单 App 前台（网易云 / 汽水）
  → collapseNow=true ⇒ applyCollapsed()：窗口缩成 24px，collapsed=true
→ 按 Home 回桌面：homeForeground 已经 true，但 1s tick 的沉浸标记还没刷新
  → want=false、collapseNow=false（home 已 true）、blankNow=false
  ⇒ else 分支 applyDockVisible(false)：collapsed 被清零，几何仍是 24px
→ 下一 tick immersive=false → want=true ⇒ applyDockVisible(true)
  → wasCollapsed=false ⇒ 不调 applyGeometry() ⇒ 窗口永久停在 24px
```

日志里的这一帧就是证据（诊断包 `cardesk-20261129-0.txt`）：

```
09:41:16.320 全局 Dock 可见性 visible=false blank=false collapsed=false homeForeground=true immersiveApp=true
09:41:16.931 全局 Dock 可见性 visible=true  blank=false collapsed=false homeForeground=true immersiveApp=false
```

`collapsed` 被那一帧抹掉之后，后面再没有任何路径会调 `applyGeometry()`，直到进程重启。

## 三、改动

### 3.1 新增 `core/dock/DockGeometry.kt`（纯函数，可单测）

把「两种态」写成数字判据，不再依赖 `collapsed` 布尔：

- `COLLAPSED_STRIP_PX = 24`；
- `barHeightPx(screenWidth)` / `fullTopY(...)` 复用 `DockBottomProbe` 的同一套公式
  （`round(屏宽 × 112 / 1920)`，1920 上是 112 / 968）；
- `collapsedTopY(screenHeight) = screenHeight - 24`；
- `isFullGeometry(width, height, x, y, screenWidth, screenHeight)`：宽度=屏宽、高=条高、x=0、
  y=正常态顶边，四者全中才算正常态。

### 3.2 `GlobalDockService` 改为「按几何还原」

- `applyGeometry()` 改用 `DockGeometry.barHeightPx(w)`；
- 新增 `ensureFullGeometry()`：拿 `params` 里**真实窗口几何**和 `realSize()` 比，
  不是正常态就 `applyGeometry()`（幂等，正常态下不会触发 `updateViewLayout`）；
- `applyDockVisible(visible)`：
  - `visible=true` → `ensureFullGeometry()` 之后再 `collapsed=false`、显示、铺不透明底；
  - `visible=false` → **只改可见性，不动几何、也不清 `collapsed`**（几何还没还原，状态必须留真）；
- `applyBlank()`（设置页 / 启动页的空白占位）同样先 `ensureFullGeometry()`；
- `applyCollapsed()` 的高度 / 位移改走 `DockGeometry`；
- 删除服务里的私有 `COLLAPSED_STRIP_PX = 24`，避免两处常量漂移。

### 3.3 新增 `app/src/test/java/com/cardesk/launcher/core/dock/DockGeometryTest.kt`

5 条用例把两种态的数字钉死：

| 用例 | 期望 |
|---|---|
| 1920 屏正常态几何 | `112 / 968`，`isFullGeometry(1920,112,0,968)` = **true** |
| 收起态 24px 窄条 | `collapsedTopY(1080)=1056`，`isFullGeometry(1920,24,0,1056)` = **false** |
| 高度还原了但 y 还停在收起态 | **false**（只改一半也得还原） |
| 宽度 / x 漂移 | **false** |
| 1280×720 等比换算 | 条高 75、顶边 645；`isFullGeometry(1280,75,0,645)` = true |

## 四、实测（AVD 5572，冷启动）

复现姿势（`OemDockPolicy.IMMERSIVE_MEDIA_APPS` 里的 `com.netease.cloudmusic.iot`；AVD 上没有网易云，
用 debug 签名的空壳包顶替，只是一个空 Activity，行为与实车一致走同一个沉浸判定）：

```
am start -n com.netease.cloudmusic.iot/.Main              # 沉浸 App 前台 → Dock 收起
am start -n com.ecarx.cardesk/com.cardesk.launcher.MainActivity   # 回桌面 → 应立即还原 112px
```

| 步骤 | 修复前（dist 4368 preview） | 修复后（本轮 `app-system.apk`） |
|---|---|---|
| 起始态（桌面） | `(0,968)(1920x112)` | `(0,968)(1920x112)` |
| 沉浸 App 前台 | `(0,1056)(1920x24)` 收起 | `(0,1056)(1920x24)` 收起（保持原行为） |
| **回桌面后** | **`(0,1056)(1920x24)` ❌ 卡住** | **`(0,968)(1920x112)` ✅ 还原** |

- 修复后同一序列**连测 3 轮**全部 112px；cardesk 进程号全程不变（无重启、无重建窗口兜底）。
- 按压 Home 键的真路径（`input keyevent KEYCODE_HOME`）同样 24px → 112px。
- 进程 crash buffer `FATAL EXCEPTION` 计数 **0**；`pidof system_server` 稳定。
- 截图：`emu-verify/shots-r325/r325-01-before-baseline-dock24.png`（修复前：底部 24px）、
  `emu-verify/shots-r325/r325-02-after-fixed-dock112.png`（修复后：整条 112px）。

发布包复验（2.0.8-preview / 4369）：把 `dist/CarDesk-platform-ecarx-cardesk-4369-preview.apk`
装进同一台 AVD 重跑同一序列，`(0,968)(1920x112)` → `(0,1056)(1920x24)` → `(0,968)(1920x112)`，
crash buffer 0；截图 `emu-verify/shots-r325/r325-03-release-4369-dock112.png`。

日志对照（同一帧，改法的效果直接可见）：

```
修复前 13:39:53.718 全局 Dock 可见性 visible=false blank=false collapsed=false homeForeground=true immersiveApp=true
       13:39:54.041 全局 Dock 可见性 visible=true  blank=false collapsed=false homeForeground=true immersiveApp=false
       → 窗口 24px（没有路径再调 applyGeometry）

修复后 13:40:25.966 全局 Dock 可见性 visible=false blank=false collapsed=true  homeForeground=true immersiveApp=true
       13:40:26.160 全局 Dock 可见性 visible=true  blank=false collapsed=false homeForeground=true immersiveApp=false
       → ensureFullGeometry() 比出 24≠112，applyGeometry() → 窗口 112px
```

## 五、诚实缺口

- 触发条件是「沉浸白名单 App 前台 → 回桌面」这一帧的竞态：自己车上不撞上就看不到，
  撞上则**必然**卡死（`collapsed` 被抹掉后没有恢复路径）。AVD 上没有网易云 / 汽水，
  复现用的是空壳包，验证的是同一条 `OemDockPolicy` 沉浸判定与同一段几何逻辑。
- 只实测 1920×1080（AVD 唯一分辨率），其它分辨率靠等比公式 + `DockGeometryTest`（1280×720）兜。
- 本轮 AVD 用 `ready2` 快照恢复时 SurfaceFlinger 反复原生崩溃（tombstone 09–12，导致一次
  system_server 重启，会打断「回桌面」那一帧），改用**冷启动**后稳定，全部判据在冷启动实例上完成。
- 问题 1（扶手箱播放/暂停键）**未改代码**：那颗物理键由车机输入服务注入标准 `KEYCODE_MEDIA_PLAY_PAUSE(85)`，
  cardesk 全链路不接 85；会话桥 claim 后原车只回调过 next 的异常假设仍待该用户关桥复测。
