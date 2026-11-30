# 第三百二十八轮：修复自动关闭启停在车机冷启动时不触发的问题

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，冷启动），包名 `com.ecarx.cardesk`。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk --offline`；单测：`testSystemUnitTest --offline`（全量 2984 / 0 / 0）。

## 一、背景与问题

台账 BUG-20261130-01 反馈：在车型 01-820A-753 上开启「开机后自动关闭启停」设置无效。
分析排查用户上传的诊断日志包 `cardesk-logs-20261130-135513.zip`：
1. 用户配置中 `iss_keep_enabled = true` 已开启；
2. 日志中全无 `收到开机广播` 或 `BootReceiver` 的记录，但有桌面冷起后正常执行驾驶模式自动切换的日志；
3. 根因：原启停自动控制 `applyIssAutoStart` 仅在 `BootReceiver.kt` 监听系统 `BOOT_COMPLETED` 广播。车机在开机或进程冷起时极常不向普通应用派发该广播；而在 `LauncherView.kt` 桌面初始化阶段只挂接了驾驶模式和热点自启，遗漏了启停自动关闭的调用。

## 二、修复方案

1. 提取统一的 `IssAutoStart` 执行端，包含异步等待车控网关就绪（最长 30s 轮询）、前置状态核查（已确凿关闭不重复下发指令）、10 分钟防抖冷却及执行结果回写 Prefs。
2. 双入口打通：在 `BootReceiver`（开机广播）与 `LauncherView`（桌面启动）统一接入 `IssAutoStart.apply`。
3. 诊断信息补充：在 `Diagnostics` 导出中增加「发动机启停自动保持」的最近执行时间与结果，方便后续排查。

## 三、验证

1. 补齐 `IssAutoStartTest` 单元测试，全量单测 2984 例全绿；
2. 车机复原 AVD（5572）实机验证通过：桌面冷起自动关闭启停，防抖冷却正常拦截，截图固化。
