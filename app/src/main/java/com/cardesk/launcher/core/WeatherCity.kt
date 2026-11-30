package com.cardesk.launcher.core

/**
 * 天气用的「城市名 ↔ 经纬度」换算（纯逻辑，便于 JVM 单测）。
 *
 * ## 为什么需要这一层
 *
 * 真机（领克 dcy11 / Android 9）实测：**系统只有 `passive,gps` 两个定位 provider，
 * 且都没有缓存位置** —— GNSS 在地库/室内永远等不到 fix，
 * 于是「拿位置 → 查天气」这条链在真机上第一步就断了。
 *
 * 但车机上**高德导航一定知道自己在哪个城市**（它的地图引擎有车联网定位），
 * 高德车机版自己就是三级兜底拿城市：
 *
 * | 级别 | 高德实现 | 位置 |
 * |---|---|---|
 * | 1 | GNSS 缓存位置 → 逆地理编码 | （`getLastKnownLocation("gnss")`） |
 * | 2 | **广播 10030 的 `CITY_NAME`** | |
 * | 3 | 写 `files/city.txt`（省-市-区） | |
 *
 * 我们用第 2/3 级拿到**城市名**，再换算成经纬度去查天气 —— 这样即使系统定位完全不可用，
 * 天气也能出来。
 *
 * ## 城市名规范化
 *
 * 照抄高德 的：
 * 「北京市」→「北京」、「XX地区」→「XX」、「XX盟」→「XX」，
 * 「香港特别行政区」→「香港」、「澳门特别行政区」→「澳门」。
 */
object WeatherCity {

    /** open-meteo 地理编码接口（城市名 → 经纬度）。 */
    const val GEOCODE_BASE = "https://geocoding-api.open-meteo.com/v1/search"

    /**
     * 从高德的「省-市-区」城市文件里取城市名。
     *
     * 高德写出来的格式（模拟器实测）：`北京市-北京市-东城区`
     * 取第二段（城市）→ 规范化 → 「北京」。
     *
     * @return 规范化后的城市名；文件为空 / 格式不认识 → null
     */
    fun pickCityFromAmapFile(text: String?): String? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split('-').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        // 「省-市-区」：第二段是城市；只有一段时就是它本身。
        val city = if (parts.size >= 2) parts[1] else parts[0]
        return normalizeCityName(city) ?: normalizeCityName(parts[0])
    }

    /**
     * 城市名规范化（照高德）。
     *
     * - 去掉末尾的「市」「地区」「盟」；
     * - 「香港特别行政区」→「香港」、「澳门特别行政区」→「澳门」；
     * - 自治区要保留（「内蒙古自治区」→「内蒙古」而不是空）。
     */
    fun normalizeCityName(raw: String?): String? {
        var name = raw?.trim().orEmpty()
        if (name.isEmpty()) return null
        if (name == "香港特别行政区") return "香港"
        if (name == "澳门特别行政区") return "澳门"
        if (name.endsWith("特别行政区")) {
            name = name.removeSuffix("特别行政区")
            return name.ifEmpty { null }
        }
        // 「内蒙古自治区」「广西壮族自治区」「新疆维吾尔自治区」这类要去「自治区」留主体
        if (name.endsWith("自治区")) {
            name = name.removeSuffix("自治区")
            return name.ifEmpty { null }
        }
        if (name.endsWith("市")) name = name.dropLast(1)
        else if (name.endsWith("地区")) name = name.dropLast(2)
        else if (name.endsWith("盟")) name = name.dropLast(1)
        return name.ifEmpty { null }
    }

    /**
     * 从高德的「省-市-区」城市文件里取**区县名**（第三三〇轮）。
     *
     * 同一份文件里第三段就是区县（`北京市-北京市-东城区` → 「东城区」），
     * 以前只取了第二段，所以有 GPS 时只能显示到市级、无 GPS 兜底时也只到市级。
     *
     * @return 规范化后的区县名；文件为空 / 没有第三段 / 格式不认识 → null
     */
    fun pickDistrictFromAmapFile(text: String?): String? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split('-').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        return normalizeDistrictName(parts[2])
    }

    /**
     * 区县名规范化（第三三〇轮）。
     *
     * 与 [normalizeCityName] 相反：**保留**「区/县/旗/市/镇/乡/街道」后缀
     * （「拱墅区」不能变成「拱墅」），但还要
     * - 去掉前面的省市前缀（「浙江省杭州市拱墅区」→「拱墅区」）；
     * - 把反查接口偶发返回的繁体后缀归一（「拱墅區」→「拱墅区」）；
     * - 丢掉明显不是行政区名的值（英文、带数字、过长）。
     *
     * @return 规范化后的区县名；认不出来 → null
     */
    fun normalizeDistrictName(raw: String?): String? {
        var name = raw?.trim().orEmpty().replace(Regex("\\s+"), "")
        if (name.isEmpty()) return null
        // 反查接口有时给繁体（BigDataCloud 的 zh 档位就是这样），只归一到简体后缀。
        name = name.replace("區", "区").replace("縣", "县").replace("鎮", "镇")
            .replace("鄉", "乡").replace("臺", "台")
        // 去掉省市前缀（「浙江省杭州市拱墅区」→「杭州市拱墅区」→「拱墅区」）。
        // 「市」只在不是名字开头时才截：「市中区」这种地名不能截成「中区」。
        val provinceCut = name.lastIndexOf("省")
        if (provinceCut in 0 until name.length - 1) name = name.substring(provinceCut + 1)
        val cityCut = name.lastIndexOf("市")
        if (cityCut in 2 until name.length - 1) name = name.substring(cityCut + 1)
        if (name.isEmpty() || name.length > 12) return null
        if (name.any { it in '0'..'9' }) return null
        val suffixOk = name.endsWith("区") || name.endsWith("县") || name.endsWith("旗") ||
            name.endsWith("市") || name.endsWith("镇") || name.endsWith("乡") ||
            name.endsWith("街道")
        return if (suffixOk) name else null
    }

    /**
     * 首页 / 状态栏显示用的地名（第三三〇轮）。
     *
     * - 城市与区县都为空 → `""`
     * - 只有城市 → 「杭州」
     * - 都有 → 「杭州 拱墅区」
     *
     * 两处复用同一个字符串，避免首页与状态栏各写一版格式。
     */
    fun displayPlaceName(city: String?, district: String?): String {
        val c = city?.trim().orEmpty()
        val d = district?.trim().orEmpty()
        if (c.isEmpty()) return d
        // 去掉「市」后缀后与城市同名（反查把市当区县返回）时按同一个地名处理。
        if (d.isEmpty() || d == c || d == (c + "市")) return c
        return "$c $d"
    }

    /**
     * 城市名 → 地理编码接口 URL。
     *
     * 用 open-meteo 的 geocoding（和天气同一个服务商，车联网不通时也能一起挂）。
     */
    fun cityGeocodeUrl(city: String): String =
        "$GEOCODE_BASE?name=${urlEncode(city)}&count=1&language=zh&format=json"

    /**
     * 解析地理编码结果(纬度, 经度)。
     *
     * 返回 null 的情况：没有 results、results 为空、纬度/经度不在合法范围内。
     */
    fun parseCityGeocode(json: String): Pair<Double, Double>? {
        val root = JsonLite.parseObject(json) ?: return null
        val results = root["results"] as? List<*> ?: return null
        val first = results.firstOrNull() as? Map<String, Any?> ?: return null
        val lat = JsonLite.double(first, "latitude", Double.NaN)
        val lon = JsonLite.double(first, "longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        return lat to lon
    }

    /** URL 编码（只留 ASCII 字母数字与 `-_.~`，其余按 UTF-8 逐字节 `%XX`）。 */
    fun urlEncode(text: String): String {
        val out = StringBuilder()
        for (b in text.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            val safe = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c in "-_.~"
            if (safe) out.append(c) else out.append('%').append("%02X".format(v))
        }
        return out.toString()
    }
}
