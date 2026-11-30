# 第三百三十轮：天气地名加强到区县级（「上海市 黄浦区」）

验证环境：AVD `Lynkco_820A_car15_arm64`（`emulator-5572`，API 28 / arm64 / 平台签名，1920×1080）。
构建：`assembleSystem -PcardeskPackage=com.ecarx.cardesk -PcardeskSystemSuffix= --offline`（BUILD SUCCESSFUL），
`install -r` 装机（versionCode 4371 / versionName 2.0.10-preview）后 `force-stop` + `am start` 冷起桌面；
单测：`testSystemUnitTest --offline` 全量 **BUILD SUCCESSFUL / 0 失败**（含本轮新增 17 条）。
包名 `com.ecarx.cardesk`。

## 一、需求

用户（第 330 轮）：

> cardesk天气目前直到市级，能不能加强到区县乡镇村级

上一轮答复的口径（已与用户对齐）：**区县可做**（数据早已在手里，只是被三处丢掉）；
**乡镇/街道尽力**（依赖系统 Geocoder 与 OSM，中国区覆盖不稳）；
**村级不做**（Open-Meteo 实测格距 0.0703°≈7.8 km，同一格点覆盖 ±3~4 km，
换到村级不会改变任何天气数值，只改名字）。本轮只落地 **T1 区县级**。

## 二、根因：区县数据一直在，被三处丢掉

1. **高德区域广播已经带区县**：`AUTONAVI_STANDARD_BROADCAST_SEND`（KEY_TYPE 10030/10077）
   的 extras 里有 `DISTRICT_NAME`（或 `AREA_NAME`）与 `AREA_CODE`，
   `AmapAreaInfo.parseArea` 早就把它们解析进 `Area(province, city, district, areaCode)`，
   但 `AmapCitySource.recordArea` 只持久化 city/province/areaCode，**district 被丢弃**，
   日志也只打 city/province/areaCode。
2. **高德城市文件已经是「省-市-区」三段**：`WeatherCity.pickCityFromAmapFile` 只取第二段（市），
   **第三段区县被丢弃**。
3. **网络反查只取市**：`pickBigDataCloudCity` 顺序 city → locality → principalSubdivision，
   `pickNominatimCity` 顺序 city → town → county → state，`systemCity` 用 Geocoder 的
   locality ?: subAdminArea ?: adminArea —— 三条链都只返回一个**城市名**，
   区县级信息（BDC 的 `localityInfo.administrative` 全层级、nominatim 的 `suburb/city_district`、
   Geocoder 的 `subAdminArea/subLocality`）都没往下取。

另外 `nominatimUrl` 用的是 `zoom=10`（市级），根本不会返回区县字段。

## 三、改动

### 3.1 新增「地名」概念（城市 + 区县两段）

- `core/WeatherDesk.kt`
  - 新顶层纯函数 `countyLevelName(raw)`：只认 **区/县/旗/市** 后缀（乡镇/街道返回 null，
    本轮不显示）；繁体 區/縣/鎮/鄉/臺 归一；含数字或超过 12 字视为脏值。
  - `sameCityName(a, b)`：按 `WeatherCity.normalizeCityName` 归一后比较，用于「区县别和城市重名」。
  - `data class PlaceName(city, district)`；`parseBigDataCloudPlace(json)` / `parseNominatimPlace(json)`。
  - `pickBigDataCloudDistrict(map, city)`：在 `localityInfo.administrative` 里取
    **adminLevel 最深且不等于城市名**的条目（实测杭州 → adminLevel 6 的「拱墅区」，
    adminLevel 8 的「东新街道」会被 countyLevelName 挡掉），拿不到再用顶层 `locality` 兜底。
  - `pickNominatimDistrict(map, city)`：按 `address.city_district → district → suburb →
    county/town/village/municipality` 顺序取第一个非空（方言与上海这类直辖市常只有 county/suburb）。
  - `systemPlace(lat, lon)` 取代 `systemCity`：city 仍是 locality→subAdminArea→adminArea，
    district 取 `countyLevelName(subAdminArea)` → `countyLevelName(subLocality)`。
  - `reversePlaceWithRetry(lat, lon): PlaceName` 取代 `reverseCityWithRetry`：
    三级（Geocoder → BigDataCloud → nominatim）逐级补全，**城市取首个强值、区县取首个非空**，
    城市已强且区县已拿到就提前收工（真机上一次网络抖动不会白跑两轮反查）。
- `core/WeatherCity.kt`
  - `pickDistrictFromAmapFile(text)`：拆「省-市-区」，取第三段并归一。
  - `normalizeDistrictName(raw)`：保留行政后缀；先剥「省」再剥「市」前缀
    （「浙江省杭州市拱墅区」→「拱墅区」）；「市中区」这类地名不会被截成「中区」。
  - `displayPlaceName(city, district)`：都空 → ""；只有城市 → 城市；
    都有 → 「杭州 拱墅区」；区县与城市同名（含「杭州市」对「杭州」）→ 只显示城市。
- `core/AmapAreaInfo.kt`：新增 `pickDistrict(area)`（`normalizeDistrictName(area?.district)`）。
- `core/AmapCitySource.kt`：新增 `broadcastDistrict`；`recordArea` 同时持久化
  `prefs.weatherDistrict`；新增 `persistedDistrict` / `readDistrictFromFile`（读 city.txt 第三段）。

### 3.2 持久化与投递

- `core/Prefs.kt`：新增 `weatherDistrict`（键 `weather_fix_district`）。
- `core/WeatherDesk.kt`
  - 新缓存键 `WEATHER_KEY_DISTRICT = "weather_last_district"`。
  - `Listener.onWeather(city, district, sky, temp)` 改为四参。
  - `deliver(...)` 增 district：只有**真有定位**（`hasPosition`）时才认区县
    （城市兜底坐标算出来的区县没有意义，直接丢）；同一次天气里区县「从无到有」会补投一次
    （`districtUpgrade`），城市变化时**整条替换**缓存里的区县（避免「上海 拱墅区」）。
  - 无定位兜底链：`amapDistrict()`（广播 → 持久化 → city.txt）、`cityFallbackDistrict`、
    `amapDistrictFor(city)`（高德区县只在城市对得上时才用）。
  - `queryNetwork` / `onCarWeatherCallback` 两条路径都把 district 带进 `deliver`。
  - `requestFresh` / 无位置恢复缓存时，一并清掉 `WEATHER_KEY_DISTRICT` 并以空区县回调。

### 3.3 反查 URL

- `bigDataCloudUrl`：`localityLanguage=zh` → **`zh-Hans`**。
  （实测 `zh` 返回繁体「拱墅區」，`zh-Hans` 返回简体「拱墅区」并且带完整 `localityInfo.administrative`。）
- `nominatimUrl`：`zoom=10` → **`zoom=14`**（市级 → 区县级）。

### 3.4 显示与诊断

- `ui/LauncherView.kt`：`weatherDistrict` 字段 + 四参回调 + `scenePage.weatherDistrict`；
  状态栏地名改 `WeatherCity.displayPlaceName(weatherCity, weatherDistrict)`
  （宽 320px ≈ 16 汉字，「杭州 拱墅区」放得下；超长仍走既有 `clipEllipsis`）。
- `ui/pages/ScenePage.kt`：`weatherDistrict` 字段；`weatherDetailText()` 用
  `displayPlaceName(city, district)`（首页天气块 = 「上海市 黄浦区 • 晴 • 轻度污染」）；
  刷新日志快照加 district。
- `core/nav/AmapDesktopGuide.kt`：收到区域广播时日志补 `district`。
- `core/log/Diagnostics.kt`：诊断包新增「高德区域广播区县」「高德城市文件区县」
  「持久化城市 … 区县=」「天气缓存 区县」四行。

### 3.5 单测（17 条新增/改写）

`WeatherDeskTest`：`countyLevelName` 接受/拒绝/繁体归一、`sameCityName`、
BDC 真实响应形状取最深区县 / locality 兜底 / 同名城市跳过、
nominatim county+suburb / 同名跳过、两个反查 URL 的 `zh-Hans` 与 `zoom=14`、
缓存键名含 `weather_last_district`。

`WeatherCityTest`：`pickDistrictFromAmapFile`（三段/两段/空）、
`normalizeDistrictName`（简体/繁体/带省市前缀/「市中区」不被截）、`displayPlaceName` 四种组合。

`AmapAreaInfoTest`：`pickDistrict` 归一与空值。

## 四、实测（AVD 5572，versionCode 4371 / 2.0.10-preview）

| # | 动作 | 结果 |
|---|---|---|
| 1 | 装机后冷起桌面（mock 定位在上海 31.23/121.473） | 日志 `网络天气使用定位 city=上海市 district=黄浦区 … source=device`；随后 `天气已投递 source=network city=上海市 district=黄浦区 sky=晴 • 轻度污染 temp=13` ✅ |
| 2 | 首页天气块截图 | 「**上海市 黄浦区** • 晴 • 轻度污染」，下方「海拔 42 m」位置不变，温度 96px 排版未受影响 ✅ |
| 3 | 状态栏截图 | 定位针 + 「**上海市 黄浦区**」+ 13° + 网络/电量/时间，未截断、未顶到翻页点 ✅ |
| 4 | 注入 `KEY_TYPE=10077 / PROVINCE_NAME 浙江省 / CITY_NAME 杭州市 / DISTRICT_NAME 拱墅区 / AREA_CODE 330105` | 日志 `收到高德区域信息 city=杭州 district=拱墅区 province=浙江省 areaCode=330105 keyType=10077`（**district 已不在解析层被丢弃**）→ `高德城市变化，重跑天气 city=杭州` ✅ |
| 5 | 同上之后的天气投递 | 因为车机有真实定位（上海），投递仍是「上海市 黄浦区」——**城市变化时区县整条替换，不会出现「上海 拱墅区」** ✅ |
| 6 | `logcat -b crash` 中 cardesk 计数 / `FATAL EXCEPTION` 计数 | **0 / 0**（缓冲里仅有一条系统蓝牙 native crash，与本应用无关）✅ |
| 7 | `dumpsys package com.ecarx.cardesk` | versionCode=4371 / versionName=2.0.10-preview ✅ |
| 8 | `testSystemUnitTest --offline` | BUILD SUCCESSFUL，0 失败 ✅ |

截图与日志（`emu-verify/shots-r330/`）：

- `after-01-home-district.png`：整屏（首页天气块 + 状态栏都是「上海市 黄浦区」）；
- `after-02-weather-district-zoom.png`：天气块与状态栏地名放大；
- `after-03-statusbar-district-zoom.png`：状态栏左侧放大；
- `logcat-weather-district.txt`：本轮实测日志（反查 city/district、投递、高德广播 district）。

## 五、诚实缺口

- **乡镇/街道本轮不显示**：BDC 的 `localityInfo.administrative` 实测能到 adminLevel 8
  （「东新街道」），但中国区系统 Geocoder 经常不可用、nominatim 覆盖也不稳，
  这轮先用 `countyLevelName` 把它挡在显示层之外；要做得先解决覆盖率问题（真车 GPS 实测）。
- **nominatim 响应形状未实测**：本机到 `nominatim.openstreetmap.org` 的 TLS 握手失败
  （`LibreSSL SSL_connect: SSL_ERROR_SYSCALL`），解析按 OSM 标准 address 键防御式实现，
  拿不到就当没有区县 —— 真车上如果这条链一直空，只影响反查的第三级兜底，不影响 BDC 与 Geocoder。
- 区县只在**有真实定位**时显示；只用城市兜底坐标（无 GPS）时区县为空，
  此时靠高德广播/城市文件补（补不到就还是只显示城市）。
- 天气数值精度没有变化：Open-Meteo 格距 7.8 km，区县名只解决「显示与兜底坐标」，
  不解决「数值更细」。
- 本轮改动已随「第三百三十轮」提交进 git；已出开发版 **2.0.10-preview（4371）**：
  `dist/CarDesk-platform-ecarx-cardesk-4371-preview.apk`，SHA-256
  `7167f26d313d42ce296bf0d8a4f042b0249e1a4cbd468b21d0973b9492eec9b5`，
  已上传 R2 开发通道（`cardesk/preview/`）并推送交流反馈群。
- 顺手修了 `tools/release.sh` 的一个既有小 bug：`$info）、$CHANNEL）` 这类
  「变量名紧贴全角括号」的写法在 `set -u` 下会被当成变量名的一部分
  （报 `info<乱码>: unbound variable`），统一改成 `${var}）`。
