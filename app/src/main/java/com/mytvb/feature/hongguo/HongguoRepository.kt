package com.mytvb.feature.hongguo

import android.content.Context
import com.mytvb.core.common.log.AppLog
import com.mytvb.feature.hongguo.net.HongguoAccount
import com.mytvb.feature.hongguo.net.HongguoApplog
import com.mytvb.feature.hongguo.net.HongguoClient
import com.mytvb.feature.hongguo.net.HongguoNetProfiles
import com.mytvb.feature.hongguo.net.HongguoVersionProfiles
import com.mytvb.feature.hongguo.net.HongguoDeviceRegister
import com.mytvb.feature.hongguo.net.HongguoHeadCache
import com.mytvb.feature.hongguo.net.HongguoIdentitySwapPolicy
import com.mytvb.feature.hongguo.net.HongguoPlay
import com.mytvb.feature.hongguo.net.HongguoSearch
import com.mytvb.feature.hongguo.net.HongguoSession
import com.mytvb.feature.hongguo.net.HongguoSync
import com.mytvb.feature.hongguo.net.HongguoWeb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 红果数据门面：统一身份管理（真注册持久化）+ feed/详情/播放/搜索/榜单 + 账号 + 本地收藏/进度。
 * 全部 IO 走 Dispatchers.IO；红果会话独立于 B 站。
 */
class HongguoRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val session = HongguoSession(appContext)
    private val client = HongguoClient(session = session)
    private val web = HongguoWeb()
    private val play = HongguoPlay()
    private val search = HongguoSearch(client)
    val account = HongguoAccount(session, client)

    init {
        // 已注册设备立即补 applog 激活埋点（哑巴设备嫌疑对策）——不等到首次
        // 播放：纯浏览会话也应带足迹（identity() 出口挂载只覆盖播放链）
        session.takeIf { it.registered && it.cdid.isNotEmpty() }?.let { s ->
            HongguoApplog.onIdentity(
                HongguoDeviceRegister.Identity(
                    s.deviceId, s.installId, s.cdid, s.openUdid, s.cookies,
                    s.klinkEgdi, s.deviceToken, s.clientUdid
                )
            )
        }
    }

    // ---- 身份（真注册，video_model/v1 直取需要） ----
    @Volatile
    private var cachedIdentity: HongguoDeviceRegister.Identity? = null

    /** 身份注册互斥（多接口并发首启防竞态烧号）。 */
    private val identityLock = Any()

    private fun identity(): HongguoDeviceRegister.Identity {
        val id = identityInner()
        // 首身份就绪即补 applog 激活埋点（哑巴设备嫌疑对策，进程内一轮；
        // fire-and-forget，见 HongguoApplog）
        HongguoApplog.onIdentity(id)
        return id
    }

    private fun identityInner(): HongguoDeviceRegister.Identity {
        cachedIdentity?.let { return it }
        session.takeIf { it.registered && it.cdid.isNotEmpty() }?.let { s ->
            HongguoDeviceRegister.Identity(
                s.deviceId, s.installId, s.cdid, s.openUdid, s.cookies,
                s.klinkEgdi, s.deviceToken, s.clientUdid
            ).also { cachedIdentity = it; return it }
        }
        return synchronized(identityLock) {
            // 双检：等锁期间其它线程可能已注册
            cachedIdentity ?: registerAndSave()
        }
    }

    /**
     * 注册新号并持久化到 session（HGTV O0/E.java registered-* 持久化复用模型）。
     * 有旧号时走身份继承重注册（registerFresh(carry)：声明旧三件套+设备指纹沿用，
     * 对照 HGTV b.java r0「device healed」的换号继承语义），首装/null 全新随机。
     */
    private fun registerAndSave(): HongguoDeviceRegister.Identity {
        val carry = cachedIdentity ?: session.takeIf { it.registered && it.cdid.isNotEmpty() }?.let { s ->
            HongguoDeviceRegister.Identity(
                s.deviceId, s.installId, s.cdid, s.openUdid, s.cookies,
                s.klinkEgdi, s.deviceToken, s.clientUdid
            )
        }
        val fresh = HongguoDeviceRegister.registerFresh(carry)
        saveIdentity(fresh)
        return fresh
    }

    private fun saveIdentity(id: HongguoDeviceRegister.Identity) {
        session.deviceId = id.deviceId
        session.installId = id.installId
        session.cdid = id.cdid
        session.openUdid = id.openUdid
        session.clientUdid = id.clientUdid
        session.cookies = id.cookies.toMutableMap()
        session.klinkEgdi = id.klinkEgdi
        session.deviceToken = id.deviceToken
        cachedIdentity = id
    }

    /* withIdentity 已删（2026-11-21）：唯一调用方 playUrl 改为同身份退避重试——
     * 失败换号重注册是重试风暴根源，且 clearAll 连坐清登录态。见 playUrl 注释。 */

    // ---- 设备失效恢复链（2026-11-21 晚，对齐 HGTV 1371 空响应善后） ----

    /** 上次指纹继承重注册时刻（60s 冷却防连续失败每集烧一号）。 */
    @Volatile private var lastReRegisterAt = 0L

    /**
     * 重注册触发判据：仅「设备拒收」特征 BIZ_101000（HGTV 走备用设备通道，我们没有
     * 备用设备池、等效动作=换号）。空 body（[HongguoPlay.EMPTY_BODY]，已进熔断）2026-11-23 探针
     * 实证与身份无关（换注册方式同样空），不再触发——重注册救不了且烧号；网络类异常
     * 不触发（重注册救不了网络）。
     */
    private fun shouldReRegisterForIdentity(e: Exception?): Boolean {
        val pe = e as? HongguoPlay.PlayException ?: return false
        return pe.code == "BIZ_101000"
    }

    /** 注册冷却闸：60s 内至多放行一次（原子占坑，占不到=冷却中不重注册）。 */
    private fun takeReRegisterGate(): Boolean = synchronized(identityLock) {
        val now = System.currentTimeMillis()
        if (now - lastReRegisterAt < RE_REGISTER_COOLDOWN_MS) return false
        lastReRegisterAt = now
        true
    }

    /**
     * 空body拉黑换号链（2026-12-15 自愈，HongguoIdentitySwapPolicy 定阈值/上限）：
     * **全新随机注册**（[HongguoDeviceRegister.registerFresh] carry=null——不带任何旧
     * device_id/openudid/cdid 继承，继承等于把黑名单带过去；与 101000 的指纹继承链是
     * 两个场景，勿混淆）→ 替换本地身份档案全套 → 重置熔断计数与冷却 → 立即重试一次。
     *
     * - 注册失败：注册内核不落盘（InMemorySession），旧档案未被触碰 = 天然回滚；熔断
     *   冷却维持 onEmptyBody 已设置的节奏，下次冷却到期再试，不中断播放链。返回 null。
     * - 重试失败（桩/真拉黑未解）：新档案保留（旧号已证实拉黑，回滚无意义），空 body
     *   计数从零重计（退避表从头涨，3 分钟起——防密集重发语义保持）。返回 null。
     * - 24h 窗口内已换 [HongguoIdentitySwapPolicy.MAX_SWAPS_PER_WINDOW]（30）次：不再换号，
     *   抛 COOLDOWN 形态异常回普通指数退避熔断（防注册请求风暴）。
     *
     * 互斥沿用 [identityLock]（与 101000 继承链、首装注册串行，防并发烧号）。
     */
    private fun swapIdentityAndRetry(vid: String, preferredPixels: Int): HongguoPlay.PlayUrl? {
        val now = System.currentTimeMillis()
        synchronized(identityLock) {
            val stamps = HongguoIdentitySwapPolicy.prune(session.identitySwapStamps, now)
            if (!HongguoIdentitySwapPolicy.canSwap(stamps, now)) {
                val remaining = HongguoPlay.cooldownRemainingMs()
                AppLog.w(
                    "Hongguo", "identity swap skipped: 24h limit " +
                        "${HongguoIdentitySwapPolicy.swapCount(stamps, now)}/${HongguoIdentitySwapPolicy.MAX_SWAPS_PER_WINDOW}" +
                        ", fallback to cooldown backoff (${(remaining + 59_999) / 60_000}min)"
                )
                throw HongguoPlay.PlayException(
                    "红果服务端限流，约 ${(remaining + 59_999) / 60_000} 分钟后再试",
                    HongguoPlay.COOLDOWN
                )
            }
            val fresh = try {
                HongguoDeviceRegister.registerFresh(null)
            } catch (e: Exception) {
                AppLog.w("Hongguo", "identity swap register failed, old identity kept (rolled back): ${e.message}")
                return null
            }
            saveIdentity(fresh)
            session.identitySwapStamps = stamps + now
            HongguoPlay.noteSuccess()
            AppLog.w(
                "Hongguo", "identity swap ok did=${fresh.deviceId.take(6)}… " +
                    "count=${HongguoIdentitySwapPolicy.swapCount(stamps, now) + 1}/${HongguoIdentitySwapPolicy.MAX_SWAPS_PER_WINDOW}" +
                    " in 24h, retry once vid=$vid"
            )
            return try {
                play.playUrl(vid, fresh, preferredPixels)
            } catch (e: Exception) {
                AppLog.w("Hongguo", "identity swap retry failed vid=$vid: ${e.message}")
                null
            }
        }
    }

    // ---- 内容缓存（首屏 TTL；进程内存级，翻页不缓存） ----
    // 一进红果页 ViewPager2 全离屏会并发拉 6 个子页（推荐/分类×3/榜单/历史），
    // 冷启动又全量重拉；榜单/分类内容变化频率低，首屏缓存 TTL 内秒显，过期才真请求。
    private data class ContentEntry(val data: Any, val at: Long)

    private val contentCache = HashMap<String, ContentEntry>()
    private val contentCacheLock = Any()

    /** 缓存时长：30 分钟。 */
    private val contentTtlMs = 30L * 60_000L

    /** 详情缓存：30 分钟（对齐 HGTV），倒计时到点释放。 */
    private val DETAIL_TTL_MS = 30L * 60_000L

    @Suppress("UNCHECKED_CAST")
    private fun <T> contentCacheGet(key: String, ttlMs: Long = contentTtlMs): T? = synchronized(contentCacheLock) {
        val entry = contentCache[key] ?: return null
        if (System.currentTimeMillis() - entry.at > ttlMs) {
            contentCache.remove(key); return null
        }
        entry.data as? T
    }

    /** 写入时顺手清扫全表过期条目：从不被 get 的条目到点也释放，缓存总量不随时间膨胀。 */
    private fun contentCachePut(key: String, data: Any) = synchronized(contentCacheLock) {
        val now = System.currentTimeMillis()
        if (contentCache.isNotEmpty()) {
            contentCache.values.removeAll { now - it.at > contentTtlMs }
        }
        contentCache[key] = ContentEntry(data, now)
    }

    // ---- feed ----
    suspend fun feed(
        path: String, offset: Int, sessionId: String,
        filters: Map<String, String> = emptyMap(), withPanel: Boolean = false
    ): HongguoClient.CategoryPage {
        // 仅首屏（offset=0 且带筛选面板）走缓存；翻页/换筛选会话照常请求
        val cacheKey = if (offset == 0 && withPanel) "feed|$path|${filters.toSortedMap()}" else null
        AppLog.d("Hongguo", "feed req offset=$offset panel=$withPanel " +
            "filters=${filters.keys} cacheProbe=${cacheKey != null}")
        cacheKey?.let {
            val cached = contentCacheGet<HongguoClient.CategoryPage>(it)
            if (cached != null) {
                AppLog.d("Hongguo", "feed cache hit key=$cacheKey items=${cached.items.size} " +
                    "rows=${cached.selectorRows.size}")
                return cached
            }
        }
        val page = withContext(Dispatchers.IO) { client.category(path, offset, sessionId, filters, withPanel) }
        cacheKey?.let { contentCachePut(it, page) }
        return page
    }

    // ---- 榜单（四板；fqnovel 被风控时网页 SSR 兜底） ----
    suspend fun rank(boardIndex: Int, offset: Int, sessionId: String): HongguoClient.RankPage =
        withContext(Dispatchers.IO) {
            // 仅首屏走缓存；App/网页兜底两条通道的成功结果同样入缓存
            val cacheKey = if (offset == 0) "rank|$boardIndex" else null
            cacheKey?.let { contentCacheGet<HongguoClient.RankPage>(it)?.let { page -> return@withContext page } }
            try {
                client.rank(boardIndex, offset, sessionId)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // App 通道空响应（模拟器传输层风控）→ 网页榜单兜底（offset 即页码）
                web.rankFromWeb(boardIndex, if (offset <= 0) 1 else offset)
            }.also { page -> cacheKey?.let { contentCachePut(it, page) } }
        }

    // ---- 搜索 ----
    /**
     * 按设置分流（存储值 hongguo_search_source："App"/"官网"，默认 App）。
     * 官网源直接走免登录分页接口（offset 即页码-1）；App 源空响应在签名通道内
     * 已轮换身份重试 3 次，全败自动回退官网一次（HGTV「App 搜索接口没有数据，
     * 已自动改用官网搜索」同款），官网也败抛原始错。
     */
    suspend fun search(
        keyword: String, offset: Int,
        cursor: HongguoSearch.SearchPage.Cursor?
    ): HongguoSearch.SearchPage = withContext(Dispatchers.IO) {
        if (appSettings.getCachedString("hongguo_search_source") == "官网") {
            return@withContext search.searchWeb(keyword, offset + 1)
        }
        try {
            search.searchTab(keyword, offset, cursor)
        } catch (e: HongguoSearch.EmptyResponseException) {
            try {
                search.searchWeb(keyword, offset + 1)
            } catch (e2: kotlinx.coroutines.CancellationException) {
                throw e2
            } catch (_: Exception) {
                throw e
            }
        }
    }

    suspend fun suggestions(keyword: String): List<String> =
        withContext(Dispatchers.IO) { search.suggestions(keyword) }

    // ---- 搜索发现（猜你想搜 + 热搜榜；匿名元数据读取，失败返回空由 UI 隐藏该区） ----
    suspend fun searchDiscovery(): HongguoClient.DiscoveryData? =
        withContext(Dispatchers.IO) {
            try {
                client.discovery()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.d("Hongguo", "discovery fail: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
        }

    // ---- 搜索历史（hongguo_local SP，最新在前、去重、≤10 条） ----
    fun searchHistory(): List<String> {
        val raw = localPrefs.getString("search_history", null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) { emptyList() }
    }

    fun saveSearchKeyword(keyword: String): List<String> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return searchHistory()
        val updated = searchHistory().toMutableList().apply {
            removeAll { it == kw }
            add(0, kw)
            while (size > 10) removeAt(lastIndex)
        }
        val arr = org.json.JSONArray()
        updated.forEach(arr::put)
        localPrefs.edit().putString("search_history", arr.toString()).apply()
        return updated
    }

    fun clearSearchHistory() {
        localPrefs.edit().remove("search_history").apply()
    }

    // ---- 详情 ----
    // 内存缓存(30min 倒计时过期) → 原生 video_detail/v1（~18KB/170ms，2026-11-14 替换
    // SSR 网页主通道——450KB HTML 冷路径 0.8~1.7s）。30 分钟对齐 HGTV，短于追更感知
    // 周期，集数更新不受影响。2026-11-28 删 SSR 回退：11-27 网页详情 vid_list 渐进
    // 加载只回前 3 集且 vid 变 v1_xxx（播放接口不认），坏兜底静默返回坏数据不如明确报错。
    suspend fun detail(seriesId: String): HongguoWeb.SeriesDetail {
        val cacheKey = "detail|$seriesId"
        contentCacheGet<HongguoWeb.SeriesDetail>(cacheKey, ttlMs = DETAIL_TTL_MS)?.let { return it }
        val d = withContext(Dispatchers.IO) {
            client.videoDetail(seriesId)
        }
        contentCachePut(cacheKey, d)
        return d
    }

    // ---- 长按菜单：相关作品 / 创作者（数据通道对照 HGTV 详情页 authorBox/relatedBox） ----

    /**
     * 相关作品（三级数据源，2026-11-13 openhongguo 反哺定稿）：
     * 1) client.related = 系列剧（plan/v1 from=single_col_same_ip_series 的 547 cell，
     *    同 IP 全部季）→ 相关推荐（from=select_panel_recommend，匿名回 401 通用推荐）；
     * 2) 仍空 → 剧名系列主干搜索（同 IP 其它季；搜索通道匿名可用）。短 TTL 同详情。
     */
    suspend fun related(seriesId: String, title: String): List<HongguoClient.Drama> {
        val cacheKey = "related|$seriesId"
        contentCacheGet<List<HongguoClient.Drama>>(cacheKey, ttlMs = DETAIL_TTL_MS)?.let { return it }
        val list = withContext(Dispatchers.IO) {
            coroutineScope {
                // 系列/推荐两路并行（原串行：单季剧系列跳常态 101116 空等，白付一跳 RTT；
                // 并行后总耗时=max，系列季命中时推荐路仅多一路轻请求）
                val seasons = async { runCatching { client.planSeriesSeasons(seriesId) }.getOrDefault(emptyList()) }
                val recommend = async { runCatching { client.planRecommend(seriesId) }.getOrDefault(emptyList()) }
                seasons.await().ifEmpty { recommend.await() }
            }.ifEmpty { relatedByTitleSearch(seriesId, title) }
        }
        contentCachePut(cacheKey, list)
        return list
    }

    /** 标题系列搜索兜底：主干搜索 → 标题含主干且非本剧。 */
    private suspend fun relatedByTitleSearch(
        seriesId: String,
        title: String
    ): List<HongguoClient.Drama> {
        val stem = seriesStem(title)
        if (stem.length < 2) return emptyList()
        val page = try {
            searchRaw(stem)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        val stemNorm = normalizeAuthor(stem)
        return page.items.asSequence()
            .filter { it.seriesId != seriesId }
            .filter { normalizeAuthor(it.title).contains(stemNorm) }
            .map { it.toDrama() }
            .toList()
    }

    /**
     * 剧名系列主干：「我家后山藏真龙第四季」→「我家后山藏真龙」、
     * 「小镇是非多之同床异梦」→「小镇是非多」；无系列词返回全名。
     */
    internal fun seriesStem(title: String): String {
        val t = title.trim()
        val m = Regex("^(.{2,}?)(第[0-9一二三四五六七八九十百]+[季部篇曲]|之.+)").find(t)
        return m?.groupValues?.get(1)?.trim()?.takeIf { it.length >= 2 } ?: t
    }

    /**
     * 本剧创作者（官方口径两级，2026-11-13 openhongguo 反哺）：
     * ① inner_feed_detail（出品方 user_name+user_id 优先，主演领衔兜底）；
     * ② miss 回落 multi-detail 书城 author/source（纯名无 userId）。
     * 命中才落 5min 缓存（空不缓存，区分「确认无」与网络失败）。
     */
    suspend fun creatorInfo(seriesId: String): HongguoClient.Creator? {
        val cacheKey = "creator|$seriesId"
        contentCacheGet<HongguoClient.Creator>(cacheKey, ttlMs = DETAIL_TTL_MS)?.let { return it }
        val creator = withContext(Dispatchers.IO) {
            coroutineScope {
                // 两路并行（原串行 miss 才发第二跳；并行后总耗时=max。HGTV 详情页
                // 出品方批量预取+LRU 命中的同思路——压缩首响延迟）
                val inner = async {
                    runCatching { client.innerFeedDetailCreators(listOf(seriesId))[seriesId] }.getOrNull()
                }
                val fallback = async {
                    runCatching { client.authorsOf(listOf(seriesId))[seriesId] }.getOrNull()
                }
                inner.await() ?: fallback.await()?.takeIf { it.isNotEmpty() }
                    ?.let { HongguoClient.Creator(userId = "", name = it) }
            }
        }
        if (creator != null) contentCachePut(cacheKey, creator)
        return creator
    }

    /**
     * 创作者作品（两级，2026-11-13 hook 官方 App 实测定稿）：
     * ① userId 直拉 personWorks——官方主页「作品›剧作」tab（sinfonlinec 域）；
     * ② 无 userId（multi-detail 兜底名场景）→ 搜名 + 搜索结果内嵌发布者
     *    user_info 直配（HGTV 原链路的最小子集，无换名/target 魔法）。
     * 结果 5min 缓存。
     */
    suspend fun authorWorks(creator: HongguoClient.Creator?, excludeSeriesId: String): List<HongguoClient.Drama> {
        val author = creator?.name.orEmpty()
        if (normalizeAuthor(author).isEmpty()) return emptyList()
        // 缓存键不含本剧 id：同作者全局一份（原键含 excludeSeriesId 致同作者每部剧
        // 各拉各的；HGTV 按出品方全局去重同款）。存全量、排除本剧在读取端过滤。
        val cacheKey = "authorworks|$author"
        contentCacheGet<List<HongguoClient.Drama>>(cacheKey, ttlMs = DETAIL_TTL_MS)
            ?.let { return it.filter { d -> d.seriesId != excludeSeriesId } }
        val works = withContext(Dispatchers.IO) {
            // ① 官方直拉：主页的「剧作」tab（有 userId 才能走）
            val direct = creator?.userId?.takeIf { it.isNotEmpty() }
                ?.let { uid -> client.personWorks(uid) }.orEmpty()
            if (direct.isNotEmpty()) {
                direct
            } else {
                worksBySearchMatch(author)
            }
        }
        contentCachePut(cacheKey, works)
        return works.filter { it.seriesId != excludeSeriesId }
    }

    /** 搜索名匹配兜底（无 userId 时）：搜索结果内嵌发布者 user_info 直配。 */
    private suspend fun worksBySearchMatch(
        author: String
    ): List<HongguoClient.Drama> = withContext(Dispatchers.IO) {
        val page = try {
            searchRaw(author)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext emptyList()
        }
        page.items.asSequence()
            .filter { matchesAuthor(it.author, author) }
            .map { it.toDrama() }
            .toList()
    }

    /** 原始搜索（关闭相关性过滤 + 不落搜索历史；通道内已重试，失败抛错由调用方兜底）。 */
    private suspend fun searchRaw(keyword: String): HongguoSearch.SearchPage =
        withContext(Dispatchers.IO) { search.searchTab(keyword, 0, null, relevanceFilter = false) }

    /** 作者名归一（HGTV E0：去空白 + 小写）。 */
    private fun normalizeAuthor(value: String): String =
        value.filterNot { it.isWhitespace() }.lowercase()

    /** 归一后非空且相等（HGTV D0）。 */
    private fun matchesAuthor(candidate: String, target: String): Boolean {
        val c = normalizeAuthor(candidate)
        return c.isNotEmpty() && c == normalizeAuthor(target)
    }

    private fun HongguoSearch.SearchResult.toDrama(): HongguoClient.Drama = HongguoClient.Drama(
        seriesId = seriesId,
        title = title,
        cover = cover,
        intro = intro,
        score = "",
        playCount = playCount,
        episodeCount = episodeCount,
        vid = "",
        tags = emptyList(),
        heatText = "",
        statusTags = emptyList(),
        seasonIndex = 0,
        multiSeason = false,
        contentType = "",
        seriesStatus = ""
    )

    // ---- 播放 ----

    /**
     * 播放地址缓存（warmup/preload 命中与 playUrl 解析的落点）：条目 = PlayUrl
     * 轻量对象（每条 <1KB），内存驻留可忽略。URL 有效期约 6h → TTL 5h 留余量，
     * 过期/未命中走实时解析（video_model/v1 直取主链路）。
     * 2026-11-18 P1 加磁盘层（对齐 HGTV P3 双层缓存）：冷启动/杀进程后重进同集
     * 免 V5 签名请求（起播关键路径最大单项）；文件 mtime 即时间戳，TTL 同内存层。
     */
    private val playUrlCacheLock = Any()
    private val playUrlCache = HashMap<String, HongguoPlay.PlayUrl>()
    private val playUrlCacheAt = HashMap<String, Long>()

    private fun takeCachedPlayUrl(key: String): HongguoPlay.PlayUrl? = synchronized(playUrlCacheLock) {
        val cached = playUrlCache[key] ?: return null
        // 写入超 TTL，或直链自身已知过期且不足安全余量（HongguoPlay.isPlayUrlExpired）：
        // 删条目当 miss，重新实时解析
        if (HongguoPlay.isPlayUrlExpired(
                playUrlCacheAt[key] ?: 0L, cached.expiresAtMs, System.currentTimeMillis(), PLAY_URL_TTL_MS
            )
        ) {
            playUrlCache.remove(key); playUrlCacheAt.remove(key)
            return null
        }
        return cached
    }

    private fun cachePlayUrl(key: String, value: HongguoPlay.PlayUrl) = synchronized(playUrlCacheLock) {
        playUrlCache[key] = value
        playUrlCacheAt[key] = System.currentTimeMillis()
        writeDiskPlayUrl(key, value)
    }

    /** 地址磁盘缓存目录（cacheDir/hongguo_playurl，全局总账管辖）。 */
    private fun playUrlDiskDir(): java.io.File =
        java.io.File(appContext.cacheDir, "hongguo_playurl").apply {
            mkdirs()
            com.mytvb.core.common.cache.GlobalCacheBudget.register(this)
        }

    /** 批量预取的磁盘层存在性判断（存在且未过期；不做反序列化，纯探测）。 */
    private fun playUrlDiskCacheHas(key: String): Boolean {
        val f = java.io.File(playUrlDiskDir(), "$key.purl")
        return f.isFile && System.currentTimeMillis() - f.lastModified() <= PLAY_URL_TTL_MS
    }

    /** 批量预取 in-flight 闸（快速连切防重复请求）。 */
    private val preloadInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** DataOutputStream 二进制序列化（writeUTF 对任意字符串安全，零第三方依赖）。 */
    private fun writeDiskPlayUrl(key: String, value: HongguoPlay.PlayUrl) {
        runCatching {
            val f = java.io.File(playUrlDiskDir(), "$key.purl")
            val tmp = java.io.File(f.path + ".tmp")
            java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(tmp), 4096)).use {
                it.writeUTF(value.url)
                it.writeUTF(value.contentKeyHex ?: "")
                it.writeUTF(value.kidHex ?: "")
                it.writeUTF(value.codec)
                it.writeUTF(value.quality)
                it.writeInt(value.width)
                it.writeInt(value.height)
                it.writeLong(value.durationSec)
                it.writeUTF(value.vid)
                it.writeInt(value.pixels)
                it.writeInt(value.availableQualities.size)
                value.availableQualities.forEach { v -> it.writeInt(v) }
                val t = value.bigThumbs
                if (t == null) it.writeBoolean(false) else {
                    it.writeBoolean(true)
                    it.writeUTF(t.imageUrl)
                    it.writeInt(t.cellWidth); it.writeInt(t.cellHeight)
                    it.writeInt(t.xLen); it.writeInt(t.intervalSec); it.writeInt(t.frameCount)
                }
                // 直链过期时刻（毫秒）：旧版本读新文件会忽略尾部字节；新版本读旧文件见下
                it.writeLong(value.expiresAtMs)
            }
            f.delete()
            if (!tmp.renameTo(f)) tmp.delete()
        }.onFailure { AppLog.d("Hongguo", "playurl disk write fail: ${it.message}") }
    }

    /** 磁盘命中结果：PlayUrl + 文件 mtime（写入时间，回填内存层沿用，防内存层被反复续命）。 */
    private fun takeDiskPlayUrl(key: String): Pair<HongguoPlay.PlayUrl, Long>? = runCatching {
        val f = java.io.File(playUrlDiskDir(), "$key.purl")
        if (!f.isFile) return null
        // mtime 即写入时间（tmp+rename 保证原子，mtime 跟随 rename 不变）
        val cachedAtMs = f.lastModified()
        val play = java.io.DataInputStream(f.inputStream().buffered()).use {
            val url = it.readUTF()
            val keyHex = it.readUTF().ifEmpty { null }
            val kidHex = it.readUTF().ifEmpty { null }
            val codec = it.readUTF()
            val quality = it.readUTF()
            val width = it.readInt(); val height = it.readInt()
            val durationSec = it.readLong()
            val vid = it.readUTF()
            val pixels = it.readInt()
            val nQuals = it.readInt()
            val quals = ArrayList<Int>(nQuals)
            repeat(nQuals) { _ -> quals.add(it.readInt()) }
            val thumbs = if (it.readBoolean()) {
                val imageUrl = it.readUTF()
                HongguoPlay.BigThumbs(
                    imageUrl, it.readInt(), it.readInt(), it.readInt(), it.readInt(), it.readInt()
                )
            } else null
            // expiresAtMs 为后加字段：改动前的旧缓存文件无尾部字节，按 0（未知）兼容
            val expiresAtMs = if (it.available() > 0) it.readLong() else 0L
            HongguoPlay.PlayUrl(
                url, keyHex, codec, quality, width, height, durationSec, vid, pixels, quals, thumbs, kidHex,
                expiresAtMs
            )
        }
        // 写入超 TTL 或直链临近过期：删条目当 miss（与内存层同口径）；删前先关流——
        // Windows 上打开中的文件删不掉，故统一挪到反序列化之后判（原 mtime 预判语义不变）
        if (HongguoPlay.isPlayUrlExpired(cachedAtMs, play.expiresAtMs, System.currentTimeMillis(), PLAY_URL_TTL_MS)) {
            f.delete()
            return null
        }
        play to cachedAtMs
    }.getOrNull()

    /** 地址失效清理（播放器 403/404 时调用）：删内存+磁盘条目，重试/重进即重新解析。 */
    fun dropPlayUrlCache(vid: String, pixels: Int) {
        val key = "$vid@$pixels"
        synchronized(playUrlCacheLock) {
            playUrlCache.remove(key); playUrlCacheAt.remove(key)
        }
        runCatching { java.io.File(playUrlDiskDir(), "$key.purl").delete() }
    }

    /** 播放地址解析（纯 Kotlin 签名+JVM okhttp；WebView 通道已删——实证从未成功）。
     *  预取命中直接返回，未命中按取源路由实时解析并回填缓存。 */
    suspend fun playUrl(vid: String, preferredPixels: Int = 0): HongguoPlay.PlayUrl =
        withContext(Dispatchers.IO) {
            val key = "$vid@$preferredPixels"
            takeCachedPlayUrl(key)?.let {
                AppLog.d("Hongguo", "playUrl cache hit vid=$vid q=$preferredPixels")
                return@withContext it
            }
            // P1 磁盘层：内存 miss 先查磁盘（冷启动重进同集），命中只回填内存（不重写磁盘）
            takeDiskPlayUrl(key)?.let { (play, cachedAtMs) ->
                AppLog.d("Hongguo", "playUrl disk hit vid=$vid q=$preferredPixels")
                // 回填内存沿用文件 mtime（写入时间），不用当前时间：否则每次冷启动回填
                // 都给内存层续命，直链已临近过期仍被当新缓存用
                synchronized(playUrlCacheLock) {
                    playUrlCache[key] = play
                    playUrlCacheAt[key] = cachedAtMs
                }
                return@withContext play
            }
            // 2026-11-23 重试链收敛（去空响应风暴）：11-23 探针实证服务端空 body 与设备
            // 身份无关（换注册方式同样空），重发、换号都救不了，只会多制造空响应，且密集
            // 空响应会让服务端把后续请求一并回空。现模型：
            // - 取址只发一次（端点回退已在 HongguoPlay 路由内）；
            // - 仅网络层异常（超时/连接失败）同身份退避 1.5s 重试一次；
            // - 仅 BIZ_101000（设备拒收）走一次指纹继承重注册后再试（对齐 HGTV 1371：
            //   仅设备失效触发 + 每调用最多一次 + 60s 注册冷却）。不清 session——旧路径
            //   session.clearAll() 会把 account_cookies/token 一并清空（播放失败一次=登录态丢失）。
            val id = identity()
            var lastError: Exception? = null
            var result: HongguoPlay.PlayUrl? = null
            for (attempt in 0..1) {
                result = try {
                    play.playUrl(vid, id, preferredPixels)
                } catch (e: Exception) {
                    AppLog.w("Hongguo", "playUrl attempt${attempt + 1} failed vid=$vid q=$preferredPixels: ${e.message}")
                    lastError = e
                    null
                }
                if (result != null) break
                // 只有网络层异常值得同身份重试；服务端的空 body/业务码重发无益
                if (attempt == 0 && lastError is java.io.IOException) {
                    kotlinx.coroutines.delay(1500)
                } else {
                    break
                }
            }
            if (result == null && shouldReRegisterForIdentity(lastError) && takeReRegisterGate()) {
                val freshId = synchronized(identityLock) { registerAndSave() }
                AppLog.w("Hongguo", "playUrl identity re-registered did=${freshId.deviceId.take(6)}… retry once vid=$vid")
                result = try {
                    play.playUrl(vid, freshId, preferredPixels)
                } catch (e: Exception) {
                    AppLog.w("Hongguo", "playUrl retry-after-reregister failed vid=$vid: ${e.message}")
                    null
                }
            }
            // 身份拉黑自愈（2026-12-15；2026-12-23 自由化）：HTTP 200 空 body 1 次即判
            // 设备级拉黑（MuMu 实证：覆盖安装旧身份恒空、卸载重装全新身份 PASS；退避等待
            // 不解封）。换全新随机身份（不带任何旧 ID 继承——继承等于把黑名单带过去，
            // 与上面 101000 继承链是两个场景）→ 重置熔断 → 立即重试一次。
            // 24h 内至多 30 次防注册请求风暴，超限抛 COOLDOWN 形态回普通熔断。
            if (result == null && (lastError as? HongguoPlay.PlayException)?.code == HongguoPlay.IDENTITY_BLOCKED) {
                try {
                    result = swapIdentityAndRetry(vid, preferredPixels)
                } catch (e: HongguoPlay.PlayException) {
                    // 24h 超限：COOLDOWN 形态透传（熔断冷却已由空 body 计数设置）
                    lastError = e
                }
            }
            result?.also {
                cachePlayUrl(key, it)
                AppLog.d("Hongguo", "playUrl resolved vid=$vid q=$preferredPixels expiresAt=${it.expiresAtMs}")
            } ?: run {
                AppLog.w("Hongguo", "playUrl resolve failed vid=$vid q=$preferredPixels: ${lastError?.message}")
                // 失败分类透传给上层：冷却/需授权/内容不可用/设备拒收沿用原始 message+code，
                // 其余统一文案 + UNKNOWN（PlayException 是 IllegalStateException 子类，上层 catch 不受影响）
                val e = lastError as? HongguoPlay.PlayException
                val (failMessage, failCode) = when {
                    e == null -> "红果播放地址解析失败" to PLAY_URL_ERROR_UNKNOWN
                    e.code == HongguoPlay.COOLDOWN ||
                        e.code == HongguoPlay.AUTH_REQUIRED ||
                        e.code == HongguoPlay.CONTENT_UNAVAILABLE ||
                        e.code == HongguoPlay.DEVICE_REJECTED ->
                        (e.message ?: "红果播放地址解析失败") to e.code
                    else -> "红果播放地址解析失败" to PLAY_URL_ERROR_UNKNOWN
                }
                throw HongguoPlay.PlayException(failMessage, failCode)
            }
        }

    /**
     * 后续剧集地址预取（起播/切集成功后调用，[com.mytvb.feature.hongguo.net.HongguoPlay.playUrlBatch]
     * 批量取址（≤5 集/请求）入缓存，切集即命中；加密流时下一集头部预取落盘——2026-11-18 P2 对齐
     * HGTV：Range 拉头部段截到 moov 结束，切集时 moov 网络段归零）。整集落地链路
     * 保留作 ClearKey 不可用/播放失败兜底（[fallbackDownload]）。
     * 已缓存的集先过滤（命中免重），全部命中直接跳过（零请求）。
     * 媒体头预取（moov+首GOP 512KB）仍只对即将播放的下一集做——CDN 数据预取
     * 与地址层互补，逐集全拉头部是流量浪费（HGTV 同款克制）。
     * [withHeadPrefetch]=false 禁用头部预取（2026-12-23 预取批量化后主链路不再用
     * false——旧『播到一半预取下下集』节流已随批量窗口取消，参数保留）。
     * 全部失败静默，切集实时解析兜底。in-flight 闸防快速连切并发重复请求。
     */
    fun preloadUpcoming(vids: List<String>, withHeadPrefetch: Boolean = true) {
        if (vids.isEmpty()) return
        val pixels = defaultQualityPixels()
        cloudScope.launch {
            if (!preloadInFlight.compareAndSet(false, true)) {
                AppLog.d("Hongguo", "preload upcoming skip (in-flight)")
                return@launch
            }
            try {
                val missing = vids.filter {
                    synchronized(playUrlCacheLock) { playUrlCache["$it@$pixels"] == null } &&
                        playUrlDiskCacheHas("$it@$pixels").not()
                }
                if (missing.isEmpty()) return@launch
                val batch = runCatching {
                    play.playUrlBatch(missing, identity(), pixels)
                }.onFailure {
                    AppLog.d("Hongguo", "preload upcoming fail first=${vids.first()}: ${it.message}")
                }.getOrNull() ?: return@launch
                batch.forEach { (vid, play) -> cachePlayUrl("$vid@$pixels", play) }
                AppLog.d("Hongguo", "preload upcoming ok ${batch.size}/${missing.size} pixels=$pixels")
                // 媒体头预取：仅即将播放的下一集（列表首个成功项）；withHeadPrefetch=false 时整体跳过
                if (withHeadPrefetch) {
                    batch.values.firstOrNull()?.let { play ->
                        if (play.contentKeyHex != null) {
                            runCatching { prefetchHead(play) }
                        } else {
                            AppLog.d("Hongguo", "prefetch next plain vid=${play.vid} (直链不走 PSSH 手术)")
                        }
                    }
                }
            } finally {
                preloadInFlight.set(false)
            }
        }
    }

    /**
     * 详情页将播集预热（2026-11-18 P0，对齐 HGTV 秒开差距分析）：详情加载成功即
     * 后台解析将播集（续看集/第 1 集）播放地址进缓存——用户看简介/选集的窗口期足够
     * 完成 V5 签名+RTT，点播放时 [playUrl] 缓存命中，起播关键路径砍掉最大单项。
     * 二轮追加：地址就绪后**连头部一起预取**（地址+moov+首GOP 全在用户点击前落盘，
     * 点播放时 CencDecryptDataSource 全命中，起播只剩解码）。
     * 失败静默（点播放实时解析兜底）。
     */
    fun warmupPlayUrl(vid: String) {
        if (vid.isEmpty()) return
        cloudScope.launch {
            runCatching { playUrl(vid, defaultQualityPixels()) }
                .onSuccess {
                    prefetchHead(it)
                    AppLog.d("Hongguo", "detail warmup ok vid=$vid")
                }
                .onFailure { AppLog.d("Hongguo", "detail warmup fail vid=$vid: ${it.message}") }
        }
    }

    /**
     * CENC 流头部预取（对齐 HGTV C0174j3 的头部预取/落盘）：Range 拉 512KB **整段**
     * 落盘（二轮优化：不只 moov——首 GOP 一起进缓存，起播首帧不等网络；moov 校验
     * 仅用于确认 box 链形态正常）；总长取自 Content-Range（仅 206 分段响应有效，
     * 200 全量直接放弃防整集误下）。CencDecryptDataSource 起播时本地命中。
     */
    private suspend fun prefetchHead(play: HongguoPlay.PlayUrl) {
        if (play.contentKeyHex == null) return
        withContext(Dispatchers.IO) {
            runCatching {
                HongguoHeadCache.ensureDir(appContext)
                if (HongguoHeadCache.load("${play.vid}@${play.pixels}") != null) {
                    AppLog.d("Hongguo", "head prefetch skip (cached) vid=${play.vid}")
                    return@runCatching
                }
                val req = okhttp3.Request.Builder()
                    .url(play.url)
                    .header("User-Agent", com.mytvb.feature.hongguo.net.HongguoHeadCache.CDN_UA)
                    .header("Range", "bytes=0-${HongguoHeadCache.PREFETCH_LIMIT - 1}")
                    .header("Accept-Encoding", "identity")
                    .build()
                cencHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206) {
                        AppLog.d("Hongguo", "head prefetch not 206 (${resp.code}) vid=${play.vid}")
                        return@use
                    }
                    val total = resp.header("Content-Range")
                        ?.substringAfterLast('/')?.toLongOrNull() ?: return@use
                    val body = resp.body?.bytes() ?: return@use
                    if (HongguoHeadCache.headEndOf(body) > 0) {
                        // key=vid@pixels：同集换 CDN host（负载均衡）也能命中
                        HongguoHeadCache.save("${play.vid}@${play.pixels}", total, body)
                        AppLog.d("Hongguo", "head prefetch ok vid=${play.vid} ${body.size}B")
                    } else {
                        AppLog.d("Hongguo", "head prefetch no moov vid=${play.vid}")
                    }
                }
            }.onFailure { AppLog.d("Hongguo", "head prefetch fail vid=${play.vid}: ${it.message}") }
        }
    }

    // ---- CENC 解密流整集落地（起播/切集/预下载共用，从 Activity 平移） ----

    /** CENC 片源下载客户端（复用连接池；此前 Activity 每次下载新建 OkHttpClient）。 */
    private val cencHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** 同文件在途下载去重：切集与预下载并发命中同一集时共享一份，防双下 8~27MB。 */
    private val inflightLock = Any()
    private val inflightDownloads = HashMap<String, kotlinx.coroutines.Deferred<String>>()

    /** CENC 缓存文件名：同集按画质档区分（vid@1080.mp4；无档位回落 vid.mp4 兼容旧缓存）。 */
    private fun cachedName(play: HongguoPlay.PlayUrl): String =
        if (play.pixels > 0) "${play.vid}@${play.pixels}.mp4" else "${play.vid}.mp4"

    /**
     * 播放地址 → 可播 URI：未加密直链原样返回；加密流缓存命中直接给本地 URI，
     * 未命中整集下载 + AES-128-CTR 解密落地（Node 同款方案，单集约 30MB）。
     * 在途去重：同文件并发调用共享一份下载。下载在 cloudScope（Supervisor）跑——
     * 调用方（播放页）销毁/取消只解除等待不中断下载，退出后仍下完落地，下次秒开。
     * 等来的在途下载失败不连坐：自己重下一次（CDN 抖动重试可过），二次失败才如实抛
     * （实测 v11-reading-video host 下载 11.5s 被 Connection reset，切集等在途被连坐报「切换失败」）。
     */
    suspend fun resolvePlayableFile(play: HongguoPlay.PlayUrl): String {
        val keyHex = play.contentKeyHex ?: return play.url
        val key = com.mytvb.feature.hongguo.net.HongguoCrypto.hexToBytes(keyHex)
        val outFile = java.io.File(HongguoMediaCache.dir(appContext), cachedName(play))
        if (outFile.isFile && outFile.length() > 0) return android.net.Uri.fromFile(outFile).toString()
        val fileName = outFile.name
        var retried = false
        while (true) {
            val deferred = synchronized(inflightLock) {
                inflightDownloads[fileName] ?: cloudScope.async(kotlinx.coroutines.Dispatchers.IO) {
                    downloadDecryptLand(play, key, outFile)
                }.also { d ->
                    inflightDownloads[fileName] = d
                    d.invokeOnCompletion {
                        synchronized(inflightLock) { if (inflightDownloads[fileName] === d) inflightDownloads.remove(fileName) }
                    }
                }
            }
            try {
                return deferred.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (retried) throw e
                retried = true
                AppLog.w("Hongguo", "cenc await fail (${e.message}), retry self vid=${play.vid}")
            }
        }
    }

    // ---- 软解密流式（2026-11-18 P3）：加密流不再整集下载，直链边下边解边播 ----

    /** 播放源决策结果：[keyHex] 非空 = 软解密流式播（DataSource 层 AES-CTR 还原，
     *  零设备 DRM 依赖）；[cacheKey]=vid@pixels（头部缓存跨 CDN host 命中）。 */
    class PlayableSource(val uri: String, val keyHex: String?, val kidHex: String?, val cacheKey: String = "")

    /**
     * 播放地址 → 播放源决策：
     * 1. 明文流：直链原样返回；
     * 2. 加密流预取/缓存命中（解密落地文件）：本地 URI（秒开）；
     * 3. 加密流未落地：**直链 + 密钥** 软解密流式播（DataSource 层 AES-CTR 还原，
     *    2026-11-18 P3 全面替代 ClearKey/MediaDrm——设备 DRM 栈兼容性无底洞）；
     *    兜底：软解流式播放失败走 [fallbackDownload] 整集下载解密。
     * 预取链路（[preloadUpcoming] 批量地址 + 首集头部落盘）与流式播并存。
     */
    suspend fun resolvePlayableSource(play: HongguoPlay.PlayUrl): PlayableSource {
        val keyHex = play.contentKeyHex ?: return PlayableSource(play.url, null, null)
        val outFile = java.io.File(HongguoMediaCache.dir(appContext), cachedName(play))
        if (outFile.isFile && outFile.length() > 0) {
            return PlayableSource(android.net.Uri.fromFile(outFile).toString(), null, null)
        }
        AppLog.d("Hongguo", "play soft-decrypt stream vid=${play.vid} q=${play.pixels}")
        return PlayableSource(play.url, keyHex, play.kidHex, "${play.vid}@${play.pixels}")
    }

    /** 兜底整集下载解密（ClearKey 播放失败时的重试路径，Activity 调用）。 */
    suspend fun fallbackDownload(play: HongguoPlay.PlayUrl): String = resolvePlayableFile(play)

    /** 下载整集 + 解密 + 原子落地（tmp 改名防半截文件被缓存命中）+ 落地后 LRU 修剪。 */
    private fun downloadDecryptLand(play: HongguoPlay.PlayUrl, key: ByteArray, outFile: java.io.File): String {
        AppLog.d("Hongguo", "cenc download start ${play.vid} q=${play.pixels}")
        val bytes = cencHttpClient.newCall(
            okhttp3.Request.Builder().url(play.url)
                .header("User-Agent", "com.phoenix.read/71332 (Linux; U; Android 15; zh_CN; 2211133C; Build/V417IR)")
                .header("Range", "bytes=0-")
                .build()
        ).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("片源下载 HTTP ${resp.code}")
            resp.body?.bytes() ?: throw IllegalStateException("片源下载为空")
        }
        AppLog.d("Hongguo", "cenc downloaded ${bytes.size}B, decrypting")
        val plain = com.mytvb.feature.hongguo.net.HongguoMp4Decrypt.decryptMp4Buffer(bytes, key)
        java.io.File(outFile.parentFile, "${play.vid}.tmp").let { tmp ->
            tmp.writeBytes(plain)
            if (!tmp.renameTo(outFile)) {
                tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
            }
        }
        AppLog.d("Hongguo", "cenc decrypted ${plain.size}B -> ${outFile.name}")
        // 落地后按「缓存限制」设置修剪旧集（LRU），预下载与观看缓存同池同口径
        HongguoMediaCache.enforceLimit(appContext)
        return android.net.Uri.fromFile(outFile).toString()
    }

    /** 切画质成功后清理同集其它档位的落地缓存（单档约 30MB，防止逐档堆积）。 */
    fun cleanupOtherQualityCaches(play: HongguoPlay.PlayUrl) {
        val keep = cachedName(play)
        HongguoMediaCache.dir(appContext).listFiles()?.forEach { f ->
            val name = f.name
            if (name != keep && name.startsWith("${play.vid}") &&
                (name == "${play.vid}.mp4" || name.matches(Regex("${play.vid}@\\d+\\.mp4")))
            ) f.delete()
        }
    }

    /**
     * 设置页「红果短剧·默认画质」存储值 → 目标档位 pixels（"默认"=0 取最高，
     * "1080P"→1080 等数字直提；无数字/未设置回落 0）。播放器起播与切集时读取。
     */
    fun defaultQualityPixels(): Int {
        val stored = appSettings.getCachedString("hongguo_quality") ?: return 0
        return Regex("\\d+").find(stored)?.value?.toIntOrNull() ?: 0
    }

    /**
     * 设置页「推荐受众」存储值（"不限"/"男频"/"女频"，默认不限；对照 HGTV recommendGender）。
     * 推荐流首拉拿到 gender 筛选面板后按名字匹配注入，会话内手动改筛选以手动为准。
     */
    fun recommendGenderStored(): String =
        appSettings.getCachedString("hongguo_recommend_gender") ?: "不限"

    private val appSettings: com.mytvb.core.common.settings.AppSettingsDataStore by lazy {
        org.koin.mp.KoinPlatform.getKoin().get()
    }

    // ---- 本地收藏 / 观看进度（独立 SP，与 B 站零共享） ----
    data class WatchRecord(
        val seriesId: String, val title: String, val cover: String,
        val episodeIndex: Int, val episodeCount: Int,
        val positionMs: Long, val durationMs: Long, val updatedAt: Long,
        /** 内容形态（content_type：1004=漫剧；云端历史/收藏行携带，本地记录默认空）。 */
        val contentType: String = ""
    )

    private val localPrefs by lazy { appContext.getSharedPreferences("hongguo_local", Context.MODE_PRIVATE) }

    /**
     * 进程内历史删除墓碑（线程安全）：removeHistory 触发的云端软删除走异步，
     * 云端尚未落库前若立即手动刷新/切页，mergedHistory/syncAfterLogin/refreshProgressFromCloud
     * 均过滤本集合，防止刚删条目被旧云端数据拉回；用户重新真实观看该剧（saveProgress pushCloud=true）时移除。
     */
    private val deletedHistoryIds: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    // ---- 账号云同步（登录态才发；本地为准、云端尽力，失败静默不影响主流程） ----

    val sync: HongguoSync by lazy { HongguoSync(session, client) }

    private val cloudScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob()
    )

    /** 登录提交作用域：不随登录弹窗关闭而取消 —— 用户已点「登录」，关窗只是不想等，这次登录应照常完成。 */
    val loginScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.Main.immediate + kotlinx.coroutines.SupervisorJob()
    )

    private fun cloudAsync(block: suspend HongguoSync.() -> Unit) {
        // 登录态已过期不再发云同步，等用户重新登录
        if (!session.loggedIn || session.sessionExpired) return
        cloudScope.launch {
            runCatching { sync.block() }
                .onFailure {
                    if (it is HongguoSync.SyncException && it.code == "SESSION_EXPIRED") {
                        AppLog.w("HongguoSync", "登录态过期，云同步停用（下次登录恢复）")
                        loginEvents.tryEmit(Unit) // 通知界面刷新登录态显示
                    } else {
                        AppLog.d("HongguoSync", "cloud sync fail: ${it.message}")
                    }
                }
        }
    }

    /** 预约列表（数据层就位，UI 入口后续接）。 */
    suspend fun subscribeList(onlyOnline: Boolean): List<HongguoSync.SubscribeItem> =
        withContext(Dispatchers.IO) { sync.subscribeList(onlyOnline) }

    /**
     * 预约全量（官方分「已上线 / 待上线」两个 tab，is_online=true/false 两路；我方预约
     * lane 只有单条列表 → 合拉）。已上线在前（可即点即看）、待上线在后，组内保持接口
     * 顺序。单侧失败不炸整体（另一侧照常显示），两路全失败才抛给调用方报错。
     */
    suspend fun subscribeAll(): List<HongguoSync.SubscribeItem> = coroutineScope {
        var lastErr: Exception? = null
        val online = async {
            try {
                subscribeList(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                AppLog.w("Hongguo", "subscribe online pull fail: ${e.message}")
                emptyList<HongguoSync.SubscribeItem>()
            }
        }
        val pending = async {
            try {
                subscribeList(false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastErr = e
                AppLog.w("Hongguo", "subscribe pending pull fail: ${e.message}")
                emptyList<HongguoSync.SubscribeItem>()
            }
        }
        (online.await() + pending.await()).also {
            if (it.isEmpty() && lastErr != null) throw lastErr
        }
    }

    /** 取消预约（我的页点选）。 */
    suspend fun cancelSubscribe(seriesId: String): Boolean =
        withContext(Dispatchers.IO) { sync.cancelSubscribe(seriesId) }

    /** 云端观看历史（手机 App 同款账号的观看记录，按最近播放倒序）。 */
    suspend fun cloudHistory(): List<HongguoSync.CloudHistoryItem> =
        withContext(Dispatchers.IO) { sync.cloudHistory() }

    /** 登录态便捷判断。 */
    val loggedIn: Boolean get() = session.loggedIn

    /**
     * 历史 tab 数据源：本地记录 + 登录态拉云端合并。
     * 同剧集新者胜（updatedAt），title/cover/集数/时长缺失时用另一侧互补；云端失败回落本地。
     */
    suspend fun mergedHistory(): List<WatchRecord> {
        val local = history().filterNot { it.seriesId in deletedHistoryIds }
        if (!session.loggedIn) return local
        return try {
            val cloud = withContext(Dispatchers.IO) { sync.cloudHistory() }
                .filterNot { it.seriesId in deletedHistoryIds }
                .map { c ->
                    WatchRecord(
                        seriesId = c.seriesId, title = c.title, cover = c.cover,
                        episodeIndex = (c.episodeIndex1 - 1).coerceAtLeast(0), episodeCount = c.episodeCount,
                        positionMs = c.positionMs, durationMs = c.durationMs, updatedAt = c.lastPlayedAtMs,
                        contentType = c.contentType
                    )
                }
            mergeByIdNewerWins(local, cloud)
                .filterNot { it.seriesId in deletedHistoryIds }
                .also {
                    AppLog.d("Hongguo", "merged history local=${local.size} cloud=${cloud.size} " +
                        "out=${it.size} top3=${it.take(3).joinToString { r -> r.seriesId }}")
                }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w("Hongguo", "cloud history merge fail: ${e.message}")
            local
        }
    }

    /** 用 other 补齐本条缺失的展示字段（新记录可能不带标题/封面）。 */
    private fun WatchRecord.fillFrom(other: WatchRecord) = copy(
        title = title.ifEmpty { other.title },
        cover = cover.ifEmpty { other.cover },
        episodeCount = if (episodeCount > 0) episodeCount else other.episodeCount,
        durationMs = if (durationMs > 0) durationMs else other.durationMs,
        contentType = contentType.ifEmpty { other.contentType }
    )

    /**
     * 收藏 tab 数据源：本地记录 + 登录态拉云端书架合并（同剧集新者胜）；
     * 云端失败回落本地。2026-11-14 补云端（此前只有本地，用户反馈收藏不是云端数据）。
     * 书架接口只回 id+collect_time（无剧卡），云端条目缺 title 时走 detail 通道补卡
     * （contentCache 30min 复用——点开详情弹窗同源秒开）；本地已有的直接借本地卡面。
     */
    suspend fun mergedFavorites(): List<WatchRecord> {
        val local = favorites()
        if (!session.loggedIn) return local
        return try {
            val localById = local.associateBy { it.seriesId }
            val cloud = withContext(Dispatchers.IO) { sync.cloudFavorites() }.map { c ->
                val base = WatchRecord(
                    seriesId = c.seriesId, title = c.title, cover = c.cover,
                    episodeIndex = 0, episodeCount = c.episodeCount,
                    positionMs = 0L, durationMs = 0L, updatedAt = c.collectedAtMs,
                    contentType = c.contentType
                )
                val borrowed = localById[c.seriesId]
                if (borrowed != null && borrowed.title.isNotEmpty() && borrowed.cover.isNotEmpty()) {
                    // 本机收藏过：直接借本地卡面（零请求）
                    base.copy(title = borrowed.title, cover = borrowed.cover,
                        episodeCount = if (base.episodeCount > 0) base.episodeCount else borrowed.episodeCount)
                } else base
            }
            // 云端新条目（本机没收藏过）并行补剧卡（title/cover 任缺即补）；补失败保留原条。
            // 原串行逐条 detail：几十条收藏要几十次顺序请求（每条几百 ms），
            // 收藏页刷新长时间无反馈——"卡住等刷新"体感主因之一；改并行后由
            // OkHttp 每主机并发上限自然限流，contentCache 30min 复用不变
            val enriched = coroutineScope {
                cloud.map { rec ->
                    async {
                        if (rec.title.isNotEmpty() && rec.cover.isNotEmpty()) return@async rec
                        try {
                            val d = detail(rec.seriesId)
                            rec.copy(title = d.drama.title, cover = d.drama.cover,
                                episodeCount = d.drama.episodeCount)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            rec
                        }
                    }
                }.awaitAll()
            }
            mergeByIdNewerWins(local, enriched).also {
                AppLog.d("Hongguo", "merged favorites local=${local.size} cloud=${enriched.size} " +
                    "out=${it.size} top3=${it.take(3).joinToString { r -> r.seriesId }}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w("Hongguo", "cloud favorites merge fail: ${e.message}")
            local
        }
    }

    /** 同剧集新者胜（updatedAt），缺失字段互补；结果按 updatedAt 倒序。 */
    private fun mergeByIdNewerWins(local: List<WatchRecord>, cloud: List<WatchRecord>): List<WatchRecord> {
        val byId = LinkedHashMap<String, WatchRecord>()
        for (r in local + cloud) {
            val old = byId[r.seriesId]
            byId[r.seriesId] = when {
                old == null -> r
                r.updatedAt > old.updatedAt -> r.fillFrom(old)
                else -> old.fillFrom(r)
            }
        }
        return byId.values.sortedByDescending { it.updatedAt }
    }

    /**
     * 登录态数据就绪事件（登录成功+云端同步落库后 emit）：红果页 ViewPager2 打开时就
     * 预载了历史/收藏/我的子页，未登录时它们已用空数据初始化，登录后不会自己刷新——
     * 各子页 collect 本事件重拉。同步失败也 emit（页面至少能重拉本地）。
     */
    val loginEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * 登录成功后立即同步（2026-11-14：此前登录后要重启才见云历史/收藏——回调只刷了
     * 账号行，云端数据没落本地，已加载的 tab 不会自己刷新）：bootVerify 保活 + 云历史/
     * 云收藏合并**落本地库**（writeRecords 直写不走 saveProgress，避免同值回传云端），
     * 完成后发 [loginEvents] 通知已预载子页重拉。
     */
    fun syncAfterLogin() {
        if (!session.loggedIn) return
        cloudScope.launch {
            runCatching {
                sync.bootVerify()
                // 云历史 → 本地（同 mergedHistory 语义，新者胜；过滤进程内已删墓碑）
                val cloudHistory = sync.cloudHistory()
                    .filterNot { it.seriesId in deletedHistoryIds }
                    .map { c ->
                        WatchRecord(
                            seriesId = c.seriesId, title = c.title, cover = c.cover,
                            episodeIndex = (c.episodeIndex1 - 1).coerceAtLeast(0),
                            episodeCount = c.episodeCount,
                            positionMs = c.positionMs, durationMs = c.durationMs,
                            updatedAt = c.lastPlayedAtMs
                        )
                    }
                val mergedHistory = mergeByIdNewerWins(history(), cloudHistory)
                    .filterNot { it.seriesId in deletedHistoryIds }
                writeRecords("history", mergedHistory.take(200))
                // 云收藏 → 本地：只同步本地已有条目的时间戳（云端新条目不落库——书架
                // 接口无剧卡，完整列表由 mergedFavorites 动态补卡，本地库保持纯本机操作记录）
                val localFav = favorites().associateBy { it.seriesId }
                val cloudFavIds = sync.cloudFavorites().associateBy { it.seriesId }
                val syncedFav = localFav.values.map { l ->
                    val c = cloudFavIds[l.seriesId]
                    if (c != null && c.collectedAtMs > l.updatedAt) l.copy(updatedAt = c.collectedAtMs) else l
                }
                writeRecords("favorites", syncedFav)
                AppLog.d("Hongguo", "syncAfterLogin done: history=${mergedHistory.size} favorites=${syncedFav.size}")
            }.onFailure {
                AppLog.d("HongguoSync", "sync after login fail: ${it.message}")
            }
            loginEvents.tryEmit(Unit)
        }
    }

    /** 登录态保活（播放启动等低频场景调用；30 分钟阈值内部判定）。 */
    fun beatIfNeeded() {
        // 登录态已过期不再发云同步，等用户重新登录
        if (!session.loggedIn || session.sessionExpired) return
        cloudScope.launch {
            runCatching { sync.beatIfNeeded(scene = "play") }
                .onFailure {
                    if (it is HongguoSync.SyncException && it.code == "SESSION_EXPIRED") {
                        AppLog.w("HongguoSync", "beat: session expired")
                        loginEvents.tryEmit(Unit) // 通知界面刷新登录态显示
                    } else {
                        AppLog.d("HongguoSync", "beat fail: ${it.message}")
                    }
                }
        }
    }

    fun favorites(): List<WatchRecord> = readRecords("favorites")

    fun isFavorite(seriesId: String): Boolean =
        localPrefs.getString("favorites", null)?.contains("\"$seriesId\"") == true

    fun toggleFavorite(record: WatchRecord): Boolean {
        val list = favorites().toMutableList()
        val existing = list.indexOfFirst { it.seriesId == record.seriesId }
        val added = if (existing >= 0) {
            list.removeAt(existing); writeRecords("favorites", list); false
        } else {
            list.add(0, record); writeRecords("favorites", list); true
        }
        // 云同步（bookshelf/video/update；登录态才发，失败不回滚本地——本地为准，云端尽力）
        cloudAsync { syncFavorite(record.seriesId, cancel = !added) }
        return added
    }

    fun history(): List<WatchRecord> = readRecords("history")

    /** 退出红果账号：清账号票据、上报冷却并清空进程内历史删除墓碑，避免切号串墓碑。 */
    fun logout() {
        account.logout()
        sync.clearReportCooldown()
        deletedHistoryIds.clear()
    }

    /**
     * 删除一条观看历史（历史货架长按菜单）：移除本地 history 记录；登录态后台发
     * 云端软删除（官方 update/v 同款），失败不回滚本地——本地为准，云端尽力。
     * 只动 history 列表，收藏不受影响；续播进度随记录一并清除（再播从头开始）。
     */
    fun removeHistory(seriesId: String) {
        deletedHistoryIds.add(seriesId)
        writeRecords("history", history().filter { it.seriesId != seriesId })
        // 同步清掉该剧 20s 云端推送节流时间戳：避免 20s 内重新短播无法立即回传云端
        localPrefs.edit().remove("last_cloud_push_$seriesId").apply()
        cloudAsync { sync.deleteHistory(seriesId) }
    }

    fun saveProgress(record: WatchRecord, vid: String = record.seriesId, pushCloud: Boolean = true) {
        if (pushCloud) {
            // 用户重新真实观看该剧：解除进程内删除墓碑
            deletedHistoryIds.remove(record.seriesId)
        }
        val list = history().filter { it.seriesId != record.seriesId }.toMutableList()
        list.add(0, record)
        writeRecords("history", list.take(200))
        // 云同步（进度+历史双通道：read_progress/upload 支持跨设备续播；节流 20s 防连发；
        // 云端进度回落本地时 pushCloud=false 防同值回传）
        val now = System.currentTimeMillis()
        val key = "last_cloud_push_${record.seriesId}"
        if (pushCloud && now - localPrefs.getLong(key, 0L) > 20_000L) {
            localPrefs.edit().putLong(key, now).apply()
            cloudAsync {
                uploadProgress(
                    record.seriesId, vid, (record.episodeIndex + 1).coerceAtLeast(1),
                    record.positionMs, record.durationMs, record.episodeCount
                )
                uploadHistory(
                    record.seriesId, (record.episodeIndex + 1).coerceAtLeast(1),
                    record.positionMs, record.durationMs, record.episodeCount
                )
                Unit
            }
        }
    }

    fun progressOf(seriesId: String): WatchRecord? =
        history().firstOrNull { it.seriesId == seriesId }

    /**
     * 云端单剧进度刷新（read_progress/get，官方进播放页必拉）：详情弹窗打开时异步调，
     * 云端比本地新（换设备/重装场景）则落本地（不回传云端）并返回 true 由调用方重算 UI；
     * 未登录/无云端记录/失败一律返回 false 静默。
     */
    suspend fun refreshProgressFromCloud(seriesId: String): Boolean {
        if (!session.loggedIn || seriesId in deletedHistoryIds) return false
        return try {
            val cloud = withContext(Dispatchers.IO) { sync.cloudProgress(seriesId) } ?: return false
            val local = progressOf(seriesId)
            if (local == null || cloud.lastPlayedAtMs > local.updatedAt) {
                saveProgress(
                    WatchRecord(
                        seriesId = cloud.seriesId,
                        title = cloud.title.ifEmpty { local?.title.orEmpty() },
                        cover = cloud.cover.ifEmpty { local?.cover.orEmpty() },
                        episodeIndex = (cloud.episodeIndex1 - 1).coerceAtLeast(0),
                        episodeCount = if (cloud.episodeCount > 0) cloud.episodeCount else local?.episodeCount ?: 0,
                        positionMs = cloud.positionMs,
                        durationMs = cloud.durationMs,
                        updatedAt = cloud.lastPlayedAtMs
                    ),
                    pushCloud = false
                )
                AppLog.d("Hongguo", "cloud progress applied: $seriesId ep=${cloud.episodeIndex1} pos=${cloud.positionMs}")
                true
            } else {
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.d("Hongguo", "cloud progress refresh fail: ${e.message}")
            false
        }
    }

    private fun readRecords(key: String): List<WatchRecord> {
        val raw = localPrefs.getString(key, null) ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                WatchRecord(
                    o.optString("sid"), o.optString("t"), o.optString("c"),
                    o.optInt("e", 0), o.optInt("n", 0),
                    o.optLong("p", 0L), o.optLong("d", 0L), o.optLong("u", 0L)
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    private fun writeRecords(key: String, list: List<WatchRecord>) {
        val arr = org.json.JSONArray()
        for (r in list) {
            arr.put(
                org.json.JSONObject()
                    .put("sid", r.seriesId).put("t", r.title).put("c", r.cover)
                    .put("e", r.episodeIndex).put("n", r.episodeCount)
                    .put("p", r.positionMs).put("d", r.durationMs).put("u", r.updatedAt)
            )
        }
        localPrefs.edit().putString(key, arr.toString()).apply()
    }

    init {
        migrateEpisodeIndexOnce()
        // 「稍后看」功能已移除（红果官方无此接口，自建本地书签下线），清掉存量孤儿数据
        localPrefs.edit().remove("watch_later").apply()
    }

    /**
     * 一次性迁移（2026-11-14）：修复前播放器把 1-based episodeIndex 直接落库，
     * 存量「看过」记录全部偏 +1（表现为详情弹窗「继续播放 第N+1集」、断点不续）。
     * 统一回 0-based：仅 e>0 减 1；e=0 是「从未播放」的收藏占位，保持不变。
     */
    private fun migrateEpisodeIndexOnce() {
        if (localPrefs.getBoolean(PREF_KEY_EP_INDEX_MIGRATED, false)) return
        for (key in listOf("history", "favorites")) {
            val list = readRecords(key)
            if (list.any { it.episodeIndex > 0 }) {
                writeRecords(
                    key,
                    list.map { if (it.episodeIndex > 0) it.copy(episodeIndex = it.episodeIndex - 1) else it }
                )
                AppLog.d("Hongguo", "migrate episodeIndex key=$key count=${list.size}")
            }
        }
        localPrefs.edit().putBoolean(PREF_KEY_EP_INDEX_MIGRATED, true).apply()
    }

    fun clearLocal() {
        localPrefs.edit().clear().apply()
    }

    companion object {
        /** 预取地址有效期约 6h（x-expires），缓存 5h 留余量防过期 URL 起播 403。 */
        private const val PLAY_URL_TTL_MS = 5L * 60 * 60 * 1000

        /** playUrl 失败透传码：未分类的取址失败（冷却/授权/内容/设备等分类码见 HongguoPlay companion）。 */
        private const val PLAY_URL_ERROR_UNKNOWN = "UNKNOWN"

        /** 指纹继承重注册冷却（对齐风暴教训：连续失败每集烧一号=农场画像）。 */
        private const val RE_REGISTER_COOLDOWN_MS = 60_000L

        /** episodeIndex 0-based 迁移标记（见 migrateEpisodeIndexOnce）。 */
        private const val PREF_KEY_EP_INDEX_MIGRATED = "migrated_episode_index_v1"

        @Volatile
        private var instance: HongguoRepository? = null

        fun get(context: Context): HongguoRepository =
            instance ?: synchronized(this) {
                instance ?: HongguoRepository(context.applicationContext).also { instance = it }
            }
    }
}
