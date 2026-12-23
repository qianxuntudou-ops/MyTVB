package com.mytvb.feature.hongguo.net

/**
 * 红果注册画像可注入档案（2026-12-23，A-min 方案）：注册链 payload/query/UA 三处的
 * 设备画像收口到 [RegProfile]，[HongguoDeviceRegister.registerFresh] 以默认参数
 * [HongguoRegProfiles.active] 注入。
 *
 * - 生产默认 [HongguoRegProfiles.active] = [HongguoRegProfiles.fixedPlayback]（注册端
 *   与播放 OFFICIAL30 形态同源固定 PGT-AN10 档案；2026-12-23 同源探针 P1 真网实测放行
 *   `REG AB RESULT dyn=len=24643 fix=len=24781` 后切换）；
 * - 回滚 = 把 active 改回 [HongguoRegProfiles.dynamic]（如实上报当前设备，与旧
 *   HongguoEnv 直读实现逐字段等值，切回即恢复旧行为）。
 */
data class RegProfile(
    /** 设备品牌（payload device_brand/device_manufacturer、query device_brand）。 */
    val brand: String,
    /** 设备型号（payload device_model、query device_type、UA 机型段）。 */
    val model: String,
    /** 系统版本（payload/query os_version、UA Android 段），如 "15" / "12"。 */
    val osVersion: String,
    /** API level 字符串（payload os_api toInt 后写、query os_api 原串）。 */
    val osApi: String,
    /** `2800*1920` 星号形态（query resolution 原串；payload 转 `x` 分隔）。 */
    val resolution: String,
    /** 密度数值（payload density_dpi 与 display_density 分档）。 */
    val densityDpi: Int,
    /** 密度字符串（query dpi）。 */
    val dpi: String,
    /** fingerprint 增量段（payload rom）。 */
    val romIncremental: String,
    /** payload rom_version（`V417IR release-keys` 空格形态；播放 query 的加号形态不在此）。 */
    val romVersion: String,
    /** UA `Build/` 段（与 HongguoEnv.ua 的 Build.ID 同源）。 */
    val buildId: String,
    /** 渠道号（payload/query channel 同源）。 */
    val channel: String,
    /** 注册 UA 的版本号段（`com.phoenix.read/<code>`）。 */
    val uaVersionCode: String,
)

object HongguoRegProfiles {

    /**
     * 现状等值档案：从 HongguoEnv 构造（如实上报当前设备），与旧直读实现逐字段等值，
     * 是生产 [active] 的默认值。uaVersionCode 保持旧注册 UA 的 73532 不变
     * （注册 UA 73532 与 payload 74332 的既有矛盾原样保留，单变量隔离不混改）。
     */
    val dynamic: RegProfile by lazy {
        RegProfile(
            brand = HongguoEnv.deviceBrand,
            model = HongguoEnv.deviceType,
            osVersion = HongguoEnv.osVersion,
            osApi = HongguoEnv.osApi,
            resolution = HongguoEnv.resolution,
            densityDpi = HongguoEnv.dpi.toInt(),
            dpi = HongguoEnv.dpi,
            romIncremental = HongguoEnv.romIncremental,
            romVersion = HongguoEnv.romVersion,
            buildId = android.os.Build.ID ?: "V417IR",
            channel = HongguoEnv.CHANNEL,
            uaVersionCode = "73532",
        )
    }

    /**
     * 固定播放档案：与播放 OFFICIAL30 生产形态完全同值。值来源 = HongguoPlay.kt
     * companion 的 PLAYBACK_* / OFFICIAL30_* 常量组（private 不便引用——两处注释互指，
     * **改播放画像必须同步本档案**，HongguoRegProfileTest 钉值断言兜住漂移）。
     *
     * uaVersionCode=74332：顺手修注册 UA 73532 与 payload version_code 74332 的内部
     * 矛盾（dynamic 保持 73532，两档案差异单变量隔离）。
     * rom/rom_version 无注册抓包样本，占位 V417IR 系（与 Build/V417IR UA 段同源）
     * **待校准**——拿到注册请求抓包样本后替换。
     */
    val fixedPlayback: RegProfile = RegProfile(
        brand = "HUAWEI",                 // OFFICIAL30_DEVICE_BRAND
        model = "PGT-AN10",               // PLAYBACK_DEVICE_TYPE
        osVersion = "12",                 // PLAYBACK_OS_VERSION
        osApi = "31",                     // OFFICIAL30_OS_API（Android 12 配对）
        resolution = "2800*1920",         // OFFICIAL30_RESOLUTION
        densityDpi = 320,                 // OFFICIAL30_DPI
        dpi = "320",                      // OFFICIAL30_DPI
        romIncremental = "V417IR",        // 占位待校准（无注册 rom 抓包样本）
        romVersion = "V417IR release-keys", // 占位待校准（同上）
        buildId = "V417IR",               // 与播放 UA Build/V417IR 同源
        channel = "vivo_8662_64",         // PLAYBACK_CHANNEL
        uaVersionCode = "74332",
    )

    /**
     * 注册画像生产默认 = [fixedPlayback]（2026-12-23 同源探针 P1 实测放行后切换：
     * 固定档案注册号与 dynamic 号同场放行、channel 双变体放行、query 双形态兼容）。
     * 回滚 = 改回 [dynamic]（如实上报当前设备），单点开关。
     */
    @Volatile
    var active: RegProfile = fixedPlayback
}
