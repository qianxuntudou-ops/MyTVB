package com.mytvb.feature.player.settings

import android.content.Context
import com.mytvb.core.common.media.VideoCodecSupport
import com.mytvb.core.common.settings.AppSettingsDataStore
import com.mytvb.feature.player.speed.PlaybackSpeedPolicy
import com.mytvb.model.video.quality.AudioQuality
import com.mytvb.model.video.quality.VideoCodecEnum
import org.koin.mp.KoinPlatform

enum class AfterPlayMode {
    NOTHING,
    RECOMMEND,
    PLAY_QUEUE,
    NEXT_EPISODE,
    // 优先合集中的下一个;没有合集下一集时回退播放列表中的下一个。
    NEXT_EPISODE_THEN_QUEUE
}

/** 默认字幕三态：关 = 从不自动开；开 = 只要有外挂字幕就自动开；自动 = 仅当视频无内嵌字幕时自动开。 */
enum class SubtitleDefaultMode {
    OFF,
    ON,
    AUTO
}

/**
 * 恢复播放进度三态：
 * ON = 恢复 + 显示提示条（3 秒窗口内按返回键/点提示条可从头播放）；
 * ON_SILENT = 静默恢复，不显示提示条（随之没有「返回键从头播放」入口，返回键即正常退出）；
 * OFF = 不恢复，从 0 开始播。
 */
enum class ResumePlaybackMode {
    OFF,
    ON,
    ON_SILENT
}

data class PlayerSettings(
    val defaultVideoQualityId: Int? = VideoQualityDefaults.DEFAULT_VIDEO_QUALITY_ID,
    val defaultAudioQualityId: Int? = VideoQualityDefaults.DEFAULT_AUDIO_QUALITY_ID,
    val defaultPlaybackSpeed: Float = 1.0f,
    val defaultVideoCodec: VideoCodecEnum? = VideoCodecEnum.HEVC,
    val afterPlayMode: AfterPlayMode = AfterPlayMode.RECOMMEND,
    val exitPlayerWhenPlaybackFinished: Boolean = true,
    val subtitleDefaultMode: SubtitleDefaultMode = SubtitleDefaultMode.AUTO,
    // 用户手动选择过的字幕语言（轨道 lan，如 ai-zh / zh-CN / en-US），自动选择时最优先匹配；空 = 从未手动选过。
    val subtitlePreferredLan: String = "",
    val subtitleTextSizePx: Int = 45,
    val showBottomProgressBar: Boolean = false,
    // 播放页左下角「N人正在看」浮层：关闭后不拉取在线人数也不显示。默认开。
    val showOnlineWatching: Boolean = true,
    // 章节/看点条（view_points）：进度条分段高亮、章节名、跨章跳转与章节面板的总开关。默认关。
    val showChapterBar: Boolean = false,
    // 直播 SC（醒目留言）左侧卡片队列：关闭后 WS 仍接收但不显示。默认开。
    val showLiveSuperChat: Boolean = true,
    val simpleKeyPress: Boolean = false,
    val showRewindFastForward: Boolean = false,
    val showNextPrevious: Boolean = false,
    val showDanmakuSwitch: Boolean = false,
    // 控制栏常驻"播放速度"按键：开启后可在播放页直接调出倍速菜单即时调倍速。
    val showPlaySpeedButton: Boolean = false,
    // 常驻显示播放倍率：开启后非 1 倍速时在播放页右下角常驻显示当前倍率。
    val showPlaybackRate: Boolean = false,
    // 音乐区视频默认 1 倍速：开启后音乐区视频起播按 1.0x，不受默认倍速影响。
    val musicZoneNormalSpeed: Boolean = false,
    val fastSeekSeconds: Int = 10,
    val resumeMode: ResumePlaybackMode = ResumePlaybackMode.ON,
    val sponsorBlockEnabled: Boolean = true,
    val sponsorBlockAutoSkip: Boolean = true,
    // 番剧/影视官方片头片尾自动跳过（pgc playurl clip_info_list）。官方运营打点，默认开。
    val skipOfficialOpEd: Boolean = true,
    // 音量均衡：PCM 级自适应响度归一（VolumeBalanceAudioProcessor），关/低/中/高四档。
    // 取代旧的系统音效方案（DynamicsProcessing/LoudnessEnhancer——部分 TV 设备驱动有 bug 会失真）。默认中档。
    val audioBalance: AudioBalanceLevel = AudioBalanceLevel.MEDIUM,
    // 无缝切清晰度：满足条件时用多清晰度 DASH MPD 源替代单档源，切档不重建播放器。默认开启。
    val seamlessQualitySwitch: Boolean = true,
    // 时间常驻显示：开启后播放画面右上角常驻显示时间（控制栏呼出时避让，控制栏本身带时钟）。默认关。
    val showAlwaysOnClock: Boolean = false,
    // 片尾连播提醒卡（issue#149）：开=片尾提前弹「即将播放」卡倒计时后切集（原行为）；
    // 关=不弹卡不倒计时，播完（STATE_ENDED）直接连播下一集。默认开。
    val autoNextReminder: Boolean = true,
    // 后台播放：开=切到后台继续出声（MediaSessionService 前台服务托管会话）；关=切后台暂停。默认关。
    val backgroundPlayback: Boolean = false,
    // 多连接下载加速：开启后视频分片走多连接并发下载，海外网络可提升加载速度。默认关。
    val multiConnectionDownload: Boolean = false
)

private object VideoQualityDefaults {
    const val DEFAULT_VIDEO_QUALITY_ID = 80
    const val DEFAULT_AUDIO_QUALITY_ID = 30280
}

object PlayerSettingsStore {

    private val appSettings: AppSettingsDataStore get() = KoinPlatform.getKoin().get()

    @Volatile
    private var cachedSettings: PlayerSettings? = null
    private var lastSettingsSnapshot: String? = null

    private const val KEY_DEFAULT_VIDEO_QUALITY = "default_video_quality"
    private const val KEY_DEFAULT_AUDIO_TRACK = "default_audio_track"
    private const val KEY_DEFAULT_PLAY_SPEED = "default_play_speed"
    private const val KEY_VIDEO_CODEC = "video_codec"
    // 与 SettingsFragment.KEY_SOFTWARE_VIDEO_DECODER 同键；存储值"开/关"（parseToggle 口径）。
    const val KEY_SOFTWARE_VIDEO_DECODER = "software_video_decoder"
    // 与 SettingsFragment.KEY_SHOW_ONLINE_WATCHING 同键；存储值"开/关"（parseToggle 口径），默认开。
    const val KEY_SHOW_ONLINE_WATCHING = "show_online_watching"
    // 与 SettingsFragment.KEY_SHOW_LIVE_SUPER_CHAT 同键；存储值"开/关"（parseToggle 口径），默认开。
    const val KEY_SHOW_LIVE_SUPER_CHAT = "show_live_super_chat"
    // 与 SettingsFragment.KEY_SHOW_CHAPTER_BAR 同键；存储值"开/关"（parseToggle 口径），默认关。
    const val KEY_SHOW_CHAPTER_BAR = "show_chapter_bar"
    // 与 SettingsFragment.KEY_BACKGROUND_PLAYBACK 同键；存储值"开/关"（parseToggle 口径），默认关。
    const val KEY_BACKGROUND_PLAYBACK = "background_playback"
    // 与 SettingsFragment.KEY_DM_BLOCK_LOTTERY 同键；存储值"开/关"（parseToggle 口径），默认关。
    const val KEY_BLOCK_LOTTERY_DANMAKU = "dm_block_lottery"
    private const val KEY_AFTER_PLAY = "after_play"
    private const val KEY_PLAY_FINISH_EXIT_PLAYER = "play_finish_exit_player"
    // 与 SettingsFragment.KEY_AUTO_NEXT_REMINDER 同键；存储值"开/关"（parseToggle 口径），默认开。
    private const val KEY_AUTO_NEXT_REMINDER = "auto_next_reminder"
    private const val KEY_SUBTITLE_DEFAULT_MODE = "subtitle_default_mode"
    private const val KEY_SUBTITLE_PREFERRED_LAN = "subtitle_preferred_lan"
    private const val KEY_SUBTITLE_TEXT_SIZE = "subtitle_text_size"
    private const val KEY_SHOW_RE_FF = "show_re_ff"
    private const val KEY_SIMPLE_KEY_PRESS = "simple_key_press"
    private const val KEY_SHOW_BOTTOM_PROGRESS_BAR = "show_bottom_progress_bar"
    private const val KEY_SHOW_NEXT_PREVIOUS = "show_next_previous"
    private const val KEY_SHOW_DM_SWITCH = "show_dm_switch"
    private const val KEY_SHOW_PLAY_SPEED_BUTTON = "show_play_speed_button"
    private const val KEY_SHOW_PLAYBACK_RATE = "show_playback_rate"
    private const val KEY_MUSIC_ZONE_NORMAL_SPEED = "music_zone_normal_speed"
    private const val KEY_FF_SEEK_SECOND = "ff_seek_second"
    // 恢复播放进度三态（ResumePlaybackMode）：存储值"开启/开启但不提示/关闭"（parseResumeMode 口径）；
    // 旧布尔值"开/关"读盘时兼容归一，不再写入。
    private const val KEY_RESUME_PLAYBACK = "resume_playback"
    private const val KEY_SPONSOR_BLOCK_ENABLED = "sponsor_block_enabled"
    private const val KEY_SPONSOR_BLOCK_AUTO_SKIP = "sponsor_block_auto_skip"
    // 与 SettingsFragment.KEY_SKIP_OFFICIAL_OP_ED 同键；存储值"开/关"（parseToggle 口径），默认开。
    const val KEY_SKIP_OFFICIAL_OP_ED = "skip_official_op_ed"
    // 旧布尔开关的 key：仅用于迁移回退读取（"开"→中档），不再写入。
    private const val KEY_AUDIO_NORMALIZE_LEGACY = "audio_normalize"
    private const val KEY_AUDIO_BALANCE = "audio_balance"
    private const val KEY_SEAMLESS_QUALITY_SWITCH = "seamless_quality_switch"
    const val KEY_SHOW_ALWAYS_ON_CLOCK = "show_always_on_clock"
    // 与 SettingsFragment.KEY_MULTI_CONNECTION_DOWNLOAD 同键；存储值"开/关"（parseToggle 口径），默认关。
    private const val KEY_MULTI_CONNECTION_DOWNLOAD = "multi_connection_download"
    // 与 SettingsFragment.KEY_MULTI_CONNECTION_THREAD_COUNT 同键；存储值"2"/"4"/"8"/"12"/"16"（原样落盘），默认 8。
    private const val KEY_MULTI_CONNECTION_THREAD_COUNT = "multi_connection_thread_count"

    fun load(context: Context): PlayerSettings {
        fun readSetting(key: String): String? = appSettings.getCachedString(key)
        val snapshot = buildString {
            append(readSetting(KEY_DEFAULT_VIDEO_QUALITY).orEmpty())
            append("|")
            append(readSetting(KEY_DEFAULT_AUDIO_TRACK).orEmpty())
            append("|")
            append(readSetting(KEY_DEFAULT_PLAY_SPEED).orEmpty())
            append("|")
            append(readSetting(KEY_VIDEO_CODEC).orEmpty())
            append("|")
            append(readSetting(KEY_AFTER_PLAY).orEmpty())
            append("|")
            append(readSetting(KEY_PLAY_FINISH_EXIT_PLAYER).orEmpty())
            append("|")
            append(readSetting(KEY_AUTO_NEXT_REMINDER).orEmpty())
            append("|")
            append(readSetting(KEY_SUBTITLE_DEFAULT_MODE).orEmpty())
            append("|")
            append(readSetting(KEY_SUBTITLE_PREFERRED_LAN).orEmpty())
            append("|")
            append(readSetting(KEY_SUBTITLE_TEXT_SIZE).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_RE_FF).orEmpty())
            append("|")
            append(readSetting(KEY_SIMPLE_KEY_PRESS).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_BOTTOM_PROGRESS_BAR).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_NEXT_PREVIOUS).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_DM_SWITCH).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_PLAY_SPEED_BUTTON).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_PLAYBACK_RATE).orEmpty())
            append("|")
            append(readSetting(KEY_MUSIC_ZONE_NORMAL_SPEED).orEmpty())
            append("|")
            append(readSetting(KEY_FF_SEEK_SECOND).orEmpty())
            append("|")
            append(readSetting(KEY_RESUME_PLAYBACK).orEmpty())
            append("|")
            append(readSetting(KEY_SPONSOR_BLOCK_ENABLED).orEmpty())
            append("|")
            append(readSetting(KEY_SPONSOR_BLOCK_AUTO_SKIP).orEmpty())
            append("|")
            append(readSetting(KEY_SKIP_OFFICIAL_OP_ED).orEmpty())
            append("|")
            append(readSetting(KEY_AUDIO_NORMALIZE_LEGACY).orEmpty())
            append("|")
            append(readSetting(KEY_AUDIO_BALANCE).orEmpty())
            append("|")
            append(readSetting(KEY_SEAMLESS_QUALITY_SWITCH).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_LIVE_SUPER_CHAT).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_CHAPTER_BAR).orEmpty())
            append("|")
            append(readSetting(KEY_SHOW_ALWAYS_ON_CLOCK).orEmpty())
            append("|")
            // 新增开关必须同步进快照，否则设置页写入后其他 key 未变会命中旧缓存读到默认值
            append(readSetting(KEY_BACKGROUND_PLAYBACK).orEmpty())
            append("|")
            append(readSetting(KEY_MULTI_CONNECTION_DOWNLOAD).orEmpty())
            append("|")
            // 新增开关必须同步进快照，否则设置页写入后其他 key 未变会命中旧缓存读到默认值
            append(readSetting(KEY_MULTI_CONNECTION_THREAD_COUNT).orEmpty())
        }
        if (snapshot == lastSettingsSnapshot) {
            return cachedSettings!!
        }
        val settings = PlayerSettings(
            defaultVideoQualityId = parseVideoQualityId(
                readSetting(KEY_DEFAULT_VIDEO_QUALITY)
            ),
            defaultAudioQualityId = parseAudioQualityId(
                readSetting(KEY_DEFAULT_AUDIO_TRACK)
            ),
            defaultPlaybackSpeed = PlaybackSpeedPolicy.nearestPlaybackSpeed(
                readSetting(KEY_DEFAULT_PLAY_SPEED)
                    ?.toFloatOrNull()
                    ?.takeIf { it > 0f }
                    ?: 1.0f
            ),
            defaultVideoCodec = parseVideoCodec(
                readSetting(KEY_VIDEO_CODEC),
                context
            ),
            afterPlayMode = when (readSetting(KEY_AFTER_PLAY)) {
                "什么都不做" -> AfterPlayMode.NOTHING
                "播推荐视频" -> AfterPlayMode.RECOMMEND
                "播列表中的下一个" -> AfterPlayMode.PLAY_QUEUE
                "播放合集中的下一个" -> AfterPlayMode.NEXT_EPISODE
                "优先合集再列表" -> AfterPlayMode.NEXT_EPISODE_THEN_QUEUE
                null, "" -> AfterPlayMode.RECOMMEND
                else -> AfterPlayMode.RECOMMEND
            },
            exitPlayerWhenPlaybackFinished = parseToggle(
                readSetting(KEY_PLAY_FINISH_EXIT_PLAYER),
                defaultValue = true
            ),
            autoNextReminder = parseToggle(
                readSetting(KEY_AUTO_NEXT_REMINDER),
                defaultValue = true
            ),
            subtitleDefaultMode = parseSubtitleDefaultMode(
                readSetting(KEY_SUBTITLE_DEFAULT_MODE)
            ),
            subtitlePreferredLan = readSetting(KEY_SUBTITLE_PREFERRED_LAN)
                ?.trim()
                .orEmpty(),
            subtitleTextSizePx = readSetting(KEY_SUBTITLE_TEXT_SIZE)
                ?.toIntOrNull()
                ?.coerceIn(30, 60)
                ?: 45,
            showBottomProgressBar = parseToggle(
                readSetting(KEY_SHOW_BOTTOM_PROGRESS_BAR),
                defaultValue = false
            ),
            showOnlineWatching = parseToggle(
                readSetting(KEY_SHOW_ONLINE_WATCHING),
                defaultValue = true
            ),
            showLiveSuperChat = parseToggle(
                readSetting(KEY_SHOW_LIVE_SUPER_CHAT),
                defaultValue = true
            ),
            showChapterBar = parseToggle(
                readSetting(KEY_SHOW_CHAPTER_BAR),
                defaultValue = false
            ),
            simpleKeyPress = parseToggle(
                readSetting(KEY_SIMPLE_KEY_PRESS),
                defaultValue = false
            ),
            showRewindFastForward = parseToggle(
                readSetting(KEY_SHOW_RE_FF),
                defaultValue = false
            ),
            showNextPrevious = parseToggle(
                readSetting(KEY_SHOW_NEXT_PREVIOUS),
                defaultValue = false
            ),
            showDanmakuSwitch = parseToggle(
                readSetting(KEY_SHOW_DM_SWITCH),
                defaultValue = false
            ),
            showPlaySpeedButton = parseToggle(
                readSetting(KEY_SHOW_PLAY_SPEED_BUTTON),
                defaultValue = false
            ),
            showPlaybackRate = parseToggle(
                readSetting(KEY_SHOW_PLAYBACK_RATE),
                defaultValue = false
            ),
            musicZoneNormalSpeed = parseToggle(
                readSetting(KEY_MUSIC_ZONE_NORMAL_SPEED),
                defaultValue = false
            ),
            fastSeekSeconds = readSetting(KEY_FF_SEEK_SECOND)
                ?.trim()
                ?.removeSuffix("s")
                ?.toIntOrNull()
                ?.coerceIn(5, 60)
                ?: 10,
            resumeMode = parseResumeMode(readSetting(KEY_RESUME_PLAYBACK)),
            sponsorBlockEnabled = parseToggle(
                readSetting(KEY_SPONSOR_BLOCK_ENABLED),
                defaultValue = true
            ),
            sponsorBlockAutoSkip = parseToggle(
                readSetting(KEY_SPONSOR_BLOCK_AUTO_SKIP),
                defaultValue = true
            ),
            skipOfficialOpEd = parseToggle(
                readSetting(KEY_SKIP_OFFICIAL_OP_ED),
                defaultValue = true
            ),
            audioBalance = parseAudioBalance(
                readSetting(KEY_AUDIO_BALANCE),
                readSetting(KEY_AUDIO_NORMALIZE_LEGACY)
            ),
            seamlessQualitySwitch = parseToggle(
                readSetting(KEY_SEAMLESS_QUALITY_SWITCH),
                defaultValue = true
            ),
            showAlwaysOnClock = parseToggle(
                readSetting(KEY_SHOW_ALWAYS_ON_CLOCK),
                defaultValue = false
            ),
            backgroundPlayback = parseToggle(
                readSetting(KEY_BACKGROUND_PLAYBACK),
                defaultValue = false
            ),
            multiConnectionDownload = parseToggle(
                readSetting(KEY_MULTI_CONNECTION_DOWNLOAD),
                defaultValue = false
            )
        )
        cachedSettings = settings
        lastSettingsSnapshot = snapshot
        return settings
    }

    fun saveAfterPlayMode(mode: AfterPlayMode) {
        appSettings.putStringBlocking(KEY_AFTER_PLAY, mode.toSettingValue())
        cachedSettings = cachedSettings?.copy(afterPlayMode = mode)
        lastSettingsSnapshot = null
    }

    /** 记录用户手动选过的字幕语言，作为后续自动选择的最高优先级。 */
    fun saveSubtitlePreferredLan(lan: String) {
        val normalized = lan.trim()
        if (normalized.isBlank()) return
        if (cachedSettings?.subtitlePreferredLan == normalized) return
        appSettings.putStringBlocking(KEY_SUBTITLE_PREFERRED_LAN, normalized)
        cachedSettings = cachedSettings?.copy(subtitlePreferredLan = normalized)
        lastSettingsSnapshot = null
    }

    /** 播放页 SC 开关按钮切换即时落盘（存储值「开/关」，与设置页 toggle 同口径）。 */
    fun saveShowLiveSuperChat(enabled: Boolean) {
        if (cachedSettings?.showLiveSuperChat == enabled) return
        appSettings.putStringBlocking(KEY_SHOW_LIVE_SUPER_CHAT, if (enabled) "开" else "关")
        cachedSettings = cachedSettings?.copy(showLiveSuperChat = enabled)
        lastSettingsSnapshot = null
    }

    private fun AfterPlayMode.toSettingValue(): String {
        return when (this) {
            AfterPlayMode.NOTHING -> "什么都不做"
            AfterPlayMode.RECOMMEND -> "播推荐视频"
            AfterPlayMode.PLAY_QUEUE -> "播列表中的下一个"
            AfterPlayMode.NEXT_EPISODE -> "播放合集中的下一个"
            AfterPlayMode.NEXT_EPISODE_THEN_QUEUE -> "优先合集再列表"
        }
    }

    private fun parseVideoQualityId(value: String?): Int? {
        return when (value?.trim()?.uppercase()) {
            null, "" -> VideoQualityDefaults.DEFAULT_VIDEO_QUALITY_ID
            "AUTO", "自动" -> null
            "8K 超高清", "8K" -> 127
            "杜比视界", "DOLBYVISION" -> 126
            "HDR VIVID", "HDRVIVID" -> 129
            "HDR 真彩", "HDR 真彩色", "HDR" -> 125
            "4K 超高清", "4K" -> 120
            "1080P 60帧", "1080P60" -> 116
            "1080P 高码率", "1080P+ 高码率", "1080P+" -> 112
            "智能修复", "SUPERRESOLUTION" -> 100
            "1080P 高清", "1080P" -> 80
            "720P 60帧", "720P60" -> 74
            "720P 准高清", "720P" -> 64
            "480P 标清", "480P" -> 32
            "360P 流畅", "360P" -> 16
            "240P 极速", "240P" -> 6
            else -> value.toIntOrNull()
        }
    }

    private fun parseAudioQualityId(value: String?): Int? {
        return when (value?.trim()?.uppercase()) {
            null, "" -> VideoQualityDefaults.DEFAULT_AUDIO_QUALITY_ID
            "192KBPS", "192K", AudioQuality.AUDIO_192K.name.uppercase() -> AudioQuality.AUDIO_192K.id
            "132KBPS", "132K", AudioQuality.AUDIO_132K.name.uppercase() -> AudioQuality.AUDIO_132K.id
            "64KBPS", "64K", AudioQuality.AUDIO_64K.name.uppercase() -> AudioQuality.AUDIO_64K.id
            "DOLBYATMOS", "杜比全景声" -> AudioQuality.AUDIO_DOLBY.id
            "HI-RES无损", "HI-RES", "HIRES" -> AudioQuality.AUDIO_HIRES.id
            else -> value.toIntOrNull()
        }
    }

    private fun parseVideoCodec(value: String?, context: Context): VideoCodecEnum? {
        return when (value?.trim()?.uppercase()) {
            null, "" -> VideoCodecSupport.defaultPreferredCodec(context)
            "AVC", "H.264", "H264" -> VideoCodecEnum.AVC
            "HEVC", "H.265", "H265" -> VideoCodecEnum.HEVC
            "AV1" -> VideoCodecEnum.AV1
            else -> VideoCodecSupport.defaultPreferredCodec(context)
        }
    }

    // ===== 解码方式（硬解优先 / 软解） =====

    /**
     * 软解开关（实时读内存缓存，播放器 selector/能力预检每次询问都会调用）。
     * 未设置过视为"关"= 硬解优先。
     */
    fun isSoftwareDecoderEnabled(): Boolean =
        appSettings.getCachedString(KEY_SOFTWARE_VIDEO_DECODER) == "开"

    fun saveSoftwareDecoderEnabled(enabled: Boolean) {
        appSettings.putStringBlocking(KEY_SOFTWARE_VIDEO_DECODER, if (enabled) "开" else "关")
    }

    /**
     * 直播「屏蔽抽奖弹幕」开关（实时读内存缓存，弹幕每条都问）。未设置过视为"关"。
     */
    fun isLotteryDanmakuBlocked(): Boolean =
        appSettings.getCachedString(KEY_BLOCK_LOTTERY_DANMAKU) == "开"

    /**
     * 多连接下载加速开关（实时读内存缓存，数据源工厂每次 open 都会问）。未设置过视为"关"。
     */
    fun isMultiConnectionDownloadEnabled(context: Context): Boolean =
        appSettings.getCachedString(KEY_MULTI_CONNECTION_DOWNLOAD) == "开"

    /**
     * 多连接线程数（实时读内存缓存，构建播放数据源工厂时读取）。未设置过或非法值视为
     * 默认 8，合法档位 2/4/8/12/16，越界值夹回 2..16。
     */
    fun multiConnectionThreadCount(context: Context): Int =
        appSettings.getCachedString(KEY_MULTI_CONNECTION_THREAD_COUNT)?.trim()?.toIntOrNull()?.coerceIn(2, 16) ?: 8

    private fun parseToggle(value: String?, defaultValue: Boolean): Boolean {
        return when (value?.trim()) {
            "开", "ON", "true", "TRUE", "1" -> true
            "关", "OFF", "false", "FALSE", "0" -> false
            else -> defaultValue
        }
    }

    /**
     * 音量均衡档位解析：新 key（关/低/中/高）优先；未设置过时回退旧布尔开关，
     * 旧"关"尊重用户选择仍为关，其余（含从未设置）落到默认中档。
     */
    private fun parseAudioBalance(value: String?, legacyValue: String?): AudioBalanceLevel {
        if (!value.isNullOrBlank()) {
            return AudioBalanceLevel.fromSettingValue(value)
        }
        return if (legacyValue?.trim() == "关") AudioBalanceLevel.OFF else AudioBalanceLevel.MEDIUM
    }

    // 换用新 key（subtitle_default_mode）后旧值（show_subtitle_default 的 关/开/自动）不再读取：
    // 自动字幕作为全新默认档对所有用户生效，重新选择后写入新 key。
    private fun parseSubtitleDefaultMode(value: String?): SubtitleDefaultMode {
        return when (value?.trim()) {
            "开启字幕", "ON", "true", "TRUE", "1" -> SubtitleDefaultMode.ON
            "关闭字幕", "OFF", "false", "FALSE", "0" -> SubtitleDefaultMode.OFF
            "自动字幕", "AUTO" -> SubtitleDefaultMode.AUTO
            else -> SubtitleDefaultMode.AUTO
        }
    }

    // 恢复播放进度：同 key（resume_playback）从布尔开关升级为三态。
    // 老账号兼容：旧布尔值"开"→开启（带提示）、"关"→关闭，未设置/未知值→默认开启。
    private fun parseResumeMode(value: String?): ResumePlaybackMode {
        return when (value?.trim()) {
            "开启但不提示" -> ResumePlaybackMode.ON_SILENT
            "关闭", "关", "false", "FALSE", "0" -> ResumePlaybackMode.OFF
            "开启", "开", "true", "TRUE", "1" -> ResumePlaybackMode.ON
            else -> ResumePlaybackMode.ON
        }
    }
}
