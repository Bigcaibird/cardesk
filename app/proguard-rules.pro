# =============================================================================
# CarDesk 保守 R8 规则（2026-12-02）
#
# 目标：**只瘦身，不改行为**。
#   - 不混淆（类名/成员名原样保留）——车机私有 SDK 大量走 Class.forName / getMethod；
#   - 不优化（不做内联、类合并、方法裁剪）——避免反射目标与隐藏 API 调用点被改写；
#   - 保留崩溃堆栈的文件名与行号——线上排障看的是 `Xxx.kt:123`，混淆后等于没有；
#   - 本应用（com.cardesk.launcher.*）与车机 SDK 命名空间（com.ecarx.*）整包 keep，
#     manifest 里的 Activity/Service/Receiver/Provider、反射入口、Kotlin 默认参数
#     桥接方法全部原样保留。
#
# 注意：`-keep class ... { *; }` 会连成员一起保留；这里刻意保守 ——
# 体积收益主要来自资源与第三方库（Kotlin stdlib）的未用代码裁剪，不靠删应用类。
# =============================================================================

# ---- 1. 保守开关：不混淆、不优化 -------------------------------------------
-dontobfuscate
-dontoptimize

# ---- 2. 崩溃堆栈可读：保留源文件名与行号 -----------------------------------
-keepattributes SourceFile,LineNumberTable
# 反射/序列化常依赖的元数据，一并保留（成本极低，缺了很难排查）
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# ---- 3. 应用自身：全量保留类与成员 -----------------------------------------
# namespace = com.cardesk.launcher；AndroidManifest 里的组件、
# ActivityView/反射入口、Kotlin 生成的 lambda/默认参数桥接都在这个命名空间下。
-keep class com.cardesk.launcher.** { *; }

# ---- 4. 车机私有 SDK 命名空间：全量保留 ------------------------------------
# 例如：
#   - app/src/system 的 com.ecarx.qq.tool.service.MusicBridgeService
#     （manifest 里按「包名 + 类名」精确匹配通知使用权白名单）；
#   - 运行时反射的 com.ecarx.xui.adaptapi.*（TBox / Car / TPMS / Input 等）。
# 即便当前 APK 里只有 MusicBridgeService，也按命名空间整体保留，
# 避免以后新增车机 SDK 适配类时漏 keep。
-keep class com.ecarx.** { *; }

# ---- 5. 其它可能被反射/清单引用的入口 --------------------------------------
# 保留所有带 main 的类（当前没有，防御性规则，避免未来加命令行入口被裁）
-keepclasseswithmembers class * {
    public static void main(java.lang.String[]);
}
# 保留 native 方法及其所属类（JNI 按名字查找）
-keepclasseswithmembernames class * {
    native <methods>;
}
# 保留 Parcelable / Serializable 的 CREATOR / 序列化字段（当前未用，防御性）
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    !static !transient <fields>;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# ---- 6. 不裁剪任何第三方库的告警（无第三方运行时依赖，保持干净） ----------
# 注：本应用刻意零运行时依赖（只有 Kotlin stdlib），不应出现 missing class warning。
# 如果 R8 报某个类缺失，先确认它是否真的来自系统隐藏 API / 编译期提供的类，
# 再只针对那一个类加 -dontwarn；不要用通配符把真正的缺失盖掉。
