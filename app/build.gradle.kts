import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 包名/版本可用 -P 覆盖，便于产出与原车桌面同包名的「替换版」：
//   gradle :app:assembleSystem -PcardeskPackage=com.ecarx.qq.tool -PcardeskVersionCode=4354
// 注意：applicationId 只影响安装身份，Kotlin/Java 包名（namespace）保持 com.cardesk.launcher 不变。
val pkgOverride = (project.findProperty("cardeskPackage") as String?)?.trim().orEmpty()

// 平台签名密钥**不必**放在 worktree 里：可以用 -PcardeskPlatformKeyDir=<绝对路径>
// 指到仓库外（例如 /Users/roy/Documents/desktopapp/cardesk/platform-key），
// 这样本地构建不会在 `git status` 里留下 `platform-key` 软链/副本。
// 不传时沿用仓库根目录的 `platform-key/`（.gitignore 已忽略）。
val platformKeyFile = (project.findProperty("cardeskPlatformKeyDir") as String?)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.let { rootProject.file(it).resolve("cardesk-platform.jks") }
    ?: rootProject.file("platform-key/cardesk-platform.jks")

// 第五十七轮：版本号的**唯一来源**是仓库根目录的 `version.properties`
// （由 `tools/release.sh` 每次出包自动 +1，也可以手动 `gradle bumpVersion`）。
// `-PcardeskVersionCode/-PcardeskVersionName` 仍可临时覆盖（调试用，不要提交）。
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val defaultVersionCode = versionProps.getProperty("versionCode")?.trim()?.toIntOrNull() ?: 4123
val defaultVersionName = versionProps.getProperty("versionName")?.trim().orEmpty().ifEmpty { "1.0.1027" }
val versionCodeOverride = (project.findProperty("cardeskVersionCode") as String?)?.toIntOrNull() ?: defaultVersionCode
val versionNameOverride = (project.findProperty("cardeskVersionName") as String?)?.trim().orEmpty().ifEmpty { defaultVersionName }

android {
    namespace = "com.cardesk.launcher"
    // compileSdk / targetSdk 与原车既有构建口径一致
    // （车机侧既有构建即 compileSdkVersion=29、targetSdkVersion=29）。
    //
    // 这不只是「口径对齐」，还直接决定**车机 SDK 能不能反射得到**：
    // Android 的隐藏 API（hidden API）限制按 targetSdk 分级 ——
    //   targetSdk 29 → 只能用「API 29 及以下支持」的成员
    //   targetSdk 34 → 只能用「API 27 及以下支持」的成员
    // `com.ecarx.sdk.weather.WeatherAPI`、`android.os.ServiceManager.getServiceNames`
    // 这些**车机/系统私有类**的成员属于新一档，targetSdk 34 会被拦掉
    // （`Method.invoke` 抛 NoSuchMethodException），
    // 而 targetSdk 29 拿得到 —— 车机天气主通路（车机天气 SDK）就是这么走的。
    compileSdk = 29

    defaultConfig {
        applicationId = pkgOverride.ifEmpty { "com.cardesk.launcher" }
        minSdk = 26
        // targetSdk 与原车既有构建一致（targetSdkVersion=29）。
        //
        // 这不只是「口径对齐」，还直接决定**车机 SDK 能不能反射得到**：
        // Android 的隐藏 API（hidden API）限制按 targetSdk 分级 ——
        //   targetSdk 29 → 只能用「API 29 及以下支持」的成员
        //   targetSdk 34 → 只能用「API 27 及以下支持」的成员
        // `com.ecarx.sdk.weather.WeatherAPI`、`android.os.ServiceManager.getServiceNames`
        // 这些**车机/系统私有类**的成员属于新一档，targetSdk 34 会被拦掉
        // （`Method.invoke` 抛 NoSuchMethodException），
        // 而 targetSdk 29 拿得到 —— 车机天气主通路（车机天气 SDK）就是这么走的。
        targetSdk = 29
        versionCode = versionCodeOverride
        versionName = versionNameOverride.ifEmpty { "0.1.0" }
        // 第一百三十三轮：仪表歌词投射的**真机式**验证需要 instrumented 测试
        // （要真的建一块副屏、真的往上面加窗口）。
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 平台签名（AOSP platform 测试密钥，与车机平台签名同一指纹）
    //
    // **密钥文件不入库**（见 `.gitignore` 的 `platform-key/`）：
    // 别人 clone 之后这个文件不存在，所以这里做**条件判断** ——
    // 有密钥就用平台签名，没有就退回 debug 签名（能构建，但装到车机上会因签名不符失败）。
    // 这样「拉下来就能编译」，而不是在配置阶段就炸。
    signingConfigs {
        create("platform") {
            if (platformKeyFile.exists()) {
                storeFile = platformKeyFile
                storePassword = "cardesk"
                keyAlias = "cardesk"
                keyPassword = "cardesk"
            }
        }
    }

    // buildTypes.system：sharedUserId=android.uid.system + 平台签名，
    // manifest 覆盖在 src/system/AndroidManifest.xml。只有落在 /system/priv-app
    // 且系统信任该证书（AOSP platform 证书）时才会被授予 uid 1000 与签名级权限。
    buildTypes {
        release {
            // 保守 R8（2026-12-02）：只做「删未用代码/资源」，**不混淆、不优化**。
            //
            // 车机侧大量链路是反射调私有 SDK（com.ecarx.* / android.app.ActivityView /
            // WindowManagerService …），混淆或优化会改类名、内联/裁剪方法，反射直接失效。
            // 所以这里开 shrink、关 obfuscate/optimize，规则见 app/proguard-rules.pro：
            //   - 全量 keep 本应用与 com.ecarx.* 的类与成员；
            //   - 保留 SourceFile/LineNumberTable，崩溃堆栈仍是可读的文件名:行号。
            // system 变体 initWith(release)，因此同样继承这套保守 R8。
            //
            // 默认规则用 proguard-android.txt（它本身带 -dontoptimize，且不混淆），
            // 再叠加自定义规则；不用 -optimize.txt，避免优化器动到反射目标。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android.txt"), "proguard-rules.pro")
        }
        create("system") {
            // 继承 release 而非 debug：关闭 debuggable，解锁 Android 9 ART 完整 AOT/JIT 优化，
            // 并减少 `.art mmap` 私有脏页（实测可省约 4~5 MiB）；同时保持 isMinifyEnabled = false
            // 以避免破坏车机私有 SDK 反射。需要调试通道时可传 `-PcardeskDebuggable=true`。
            initWith(getByName("release"))
            val debuggableOverride = (project.findProperty("cardeskDebuggable") as String?)?.toBoolean() == true
            isDebuggable = debuggableOverride
            signingConfig = if (platformKeyFile.exists()) {
                signingConfigs.getByName("platform")
            } else {
                signingConfigs.getByName("debug")
            }
            applicationIdSuffix = ""
            // 第三百零九轮：在线更新分「正式版 / 开发版」两条通道，开发版的
            // versionName 用 `-preview` 收尾（诊断包、更新弹窗、设置页一眼能分开）。
            // 发布脚本 `tools/release.sh` 出开发版时传 `-PcardeskSystemSuffix=-preview`；
            // 手动 `assembleSystem` 不传，保持仓库既有约定 `-system`。
            versionNameSuffix = (project.findProperty("cardeskSystemSuffix") as String?) ?: "-system"
        }
    }

    compileOptions {
        // compileSdk 29 要求 Java 8 源码/字节码（AGP 会拦 Java 9+ 的 source/target）。
        // 车机是 Android 9（API 28），Java 8 字节码原生支持，没有兼容问题。
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    // system 变体关闭 debuggable 后，AGP 会把 lintVitalAnalyzeSystem 挂进 assembleSystem，
    // 而离线工具链缓存里没有 lint-gradle，关闭 checkReleaseBuilds 以保持 --offline 构建可用。
    lint {
        checkReleaseBuilds = false
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true

        // 测试 worker 的堆（第159轮）。
        //
        // AGP 默认只给 test worker 512MB，而 Robolectric 在**首次**初始化沙箱时
        // 要把 android-all jar 解进内存 —— 512MB 直接 `OutOfMemoryError: Java heap space`，
        // 表现为「测试类 classMethod FAILED」，但和被测代码毫无关系。
        //
        // 给到 3GB，离屏渲染测试（PreviewRenderTest 等起 Activity + 画 1920×1080 位图）
        // 才有足够余量。堆开大不会拖慢正常用例 —— 用多少给多少。
        unitTests.all {
            it.maxHeapSize = "3g"
        }
    }
}

// system 构建默认产出与原车桌面同包名的「替换版」：
//   assembleSystem                 → com.ecarx.qq.tool, versionCode 4354, 平台签名
//   assembleDebug                  → com.cardesk.launcher, versionCode 1, debug 签名
//
// 「自有包名 + 亿咖通前缀」的 system 版（与原车桌面**并存**、不覆盖它）：
//   第四十二轮（4123）起包名从 com.ecarx.qq.cardesk 改成 **com.ecarx.cardesk**（去掉中间的 qq）。
//   assembleSystem -PcardeskPackage=com.ecarx.cardesk \
//                  -PcardeskVersionCode=4123 -PcardeskVersionName=1.0.1027-lynkco-tool-cardesk
//   → com.ecarx.cardesk，versionName 自动追加 "-system"，同样是平台签名 + uid 1000。
// 指定 -PcardeskPackage 后不再走「替换版」逻辑（版本号不会被抬到 4354）。
//
// versionCode 的约定：versionName = "1.0.0" + (versionCode - 3096)
//   原车桌面 4353 ↔ 1.0.01257；4385 ↔ 1.0.01289；… 所以 1.0.1027 → 4123。
androidComponents {
    onVariants(selector().withBuildType("system")) { variant ->
        // 只有「默认（未用 -PcardeskPackage 指定包名）」的 system 构建才是替换版，
        // 才改成原车包名并把版本号抬到 4354 以上。
        val replacement = pkgOverride.isEmpty()
        if (replacement) {
            variant.applicationId.set("com.ecarx.qq.tool")
        }
        variant.outputs.forEach { output ->
            output.versionCode.set(
                if (replacement) maxOf(versionCodeOverride, 4354) else versionCodeOverride,
            )
            if (replacement && versionNameOverride.isEmpty()) {
                output.versionName.set("1.0.01258-lynkco-tool-cardesk")
            }
        }
    }
}

dependencies {
    // 刻意不引入任何运行时依赖：纯 framework API 实现，减小包体、也方便直接丢进 AOSP 源码树
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    // instrumented 测试只用来验证「歌词窗口能挂到第二块屏上」这一件事。
    // 只引 runner（JUnit4 入口 `androidx.test.runner.AndroidJUnit4` 就在这个包里），
    // 不引 espresso / ext:junit —— 少一个依赖就少一处版本冲突，
    // 而且版本必须压住：compileSdk 只有 29，太新的 androidx.test 会报 minCompileSdk 过高。
    androidTestImplementation("androidx.test:runner:1.3.0")
}
