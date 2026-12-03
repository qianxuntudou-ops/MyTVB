package com.mytvb.network.api

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.mytvb.model.BaseResponse
import com.mytvb.model.common.CollectionResultModel
import com.mytvb.model.common.GiveCoinResultModel
import com.mytvb.model.common.ArchiveRelationModel
import com.mytvb.model.common.CheckGiveCoinModel
import com.mytvb.model.common.TripleActionResultModel
import com.mytvb.model.common.ServerTimeModel
import com.mytvb.model.user.UserStatModel
import com.mytvb.model.user.UserSpaceInfo
import com.mytvb.model.user.UserDetailInfoModel
import com.mytvb.model.user.CheckRelationModel
import com.mytvb.model.user.GetFollowUserWrapper
import com.mytvb.model.user.ScanQrModel
import com.mytvb.model.user.SignInResultModel
import com.mytvb.model.user.SsoListModel
import com.mytvb.model.user.TvQrCodeData
import com.mytvb.model.user.TvPollData
import com.mytvb.model.video.VideoModel
import com.mytvb.model.video.detail.VideoDetailModel
import com.mytvb.model.video.VideoPvModel
import com.mytvb.model.video.HistoryListResponse
import com.mytvb.model.video.LaterWatchWrapper
import com.mytvb.model.video.RegionVideoListWrapper
import com.mytvb.model.video.UserDynamicResponse
import com.mytvb.model.video.DynamicFeedResponse
import com.mytvb.model.video.GetVideoByChannelWrapper
import com.mytvb.model.player.OnlineTotalModel
import com.mytvb.model.player.PgcV2Result
import com.mytvb.model.player.PlayInfoModel
import com.mytvb.model.player.VideoSnapshotData
import com.mytvb.model.recommend.RecommendListDataModel
import com.mytvb.model.favorite.FavoriteFolderModel
import com.mytvb.model.favorite.CheckFavoriteModel
import com.mytvb.model.favorite.FavoriteFolderDetailWrapper
import com.mytvb.model.favorite.FavoriteFoldersWrapper
import com.mytvb.model.favorite.FolderDetailModel
import com.mytvb.model.live.*
import com.mytvb.model.interaction.InteractionInfo
import com.mytvb.model.interaction.InteractionModel
import com.mytvb.model.search.SearchAllResponseData
import com.mytvb.model.series.CheckUserSeriesResult
import com.mytvb.model.series.EpisodesDetailModel
import com.mytvb.model.series.FollowSeriesResult
import com.mytvb.model.series.MyFollowingResponseWrapper
import com.mytvb.model.series.RelatedRecommendResult
import com.mytvb.model.series.SeasonArchivesResponse
import com.mytvb.model.series.SeasonSectionResult
import com.mytvb.model.series.SeasonsSeriesListResponse
import com.mytvb.model.series.timeline.GetTimeLineWrapper
import com.mytvb.network.response.Base2Response
import com.mytvb.network.response.BaseBaseResponse
import com.mytvb.network.response.GetAllSeriesWrapper
import com.mytvb.network.response.GetLaneWrapper
import com.mytvb.network.response.ListDataModel
import com.mytvb.network.response.PlayerInfoDataWrapper
import okhttp3.ResponseBody
import retrofit2.http.*

interface ApiService {

    @GET("https://www.bilibili.com/")
    suspend fun getMainPage(): ResponseBody

    @GET("x/web-interface/nav")
    suspend fun getUserDetailInfo(): BaseResponse<UserDetailInfoModel>

    @GET("x/web-interface/nav/stat")
    suspend fun getUserStat(): BaseResponse<UserStatModel>

    @GET("x/relation/stat")
    suspend fun getRelationStat(
        @Query("vmid") vmid: Long
    ): BaseResponse<UserStatModel>

    @GET("x/relation/followings")
    suspend fun getFollowing(
        @Query("vmid") vmid: Long,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int,
        // 排序（issue#142）：null=关注顺序，attention=最常访问（仅 vmid=自己时生效）；Retrofit 对 null 不拼参数
        @Query("order_type") orderType: String? = null
    ): BaseResponse<GetFollowUserWrapper>

    @GET("x/relation/followers")
    suspend fun getFollower(
        @Query("vmid") vmid: Long,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int
    ): BaseResponse<GetFollowUserWrapper>

    @GET("x/space/arc/list")
    suspend fun getUserDynamic(
        @Query("mid") mid: Long,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int,
        @Query("order") order: String = "pubdate"
    ): BaseResponse<UserDynamicResponse>

    @GET("x/space/wbi/arc/search")
    suspend fun getUserArcSearch(
        @QueryMap params: Map<String, String>
    ): BaseResponse<UserDynamicResponse>

    /** UP 主合集与系列列表（含"直播回放"自动系列），旧版网页版接口：page_num 真翻页、page.total 为总条数。
     *  Referer 由 HeaderInterceptor 对 web-space 路径统一置为 space.bilibili.com（必须，否则 -400）。 */
    @GET("x/polymer/web-space/seasons_series_list")
    suspend fun getSeasonsSeriesListLegacy(
        @QueryMap params: Map<String, String>
    ): BaseResponse<SeasonsSeriesListResponse>

    /** 同上的新版接口（home/seasons_series）：实测忽略 page_num、只返回第一页（合集 >20 个即缺），
     *  仅作旧版接口失效时的兜底。 */
    @GET("x/polymer/web-space/home/seasons_series")
    suspend fun getSeasonsSeriesList(
        @QueryMap params: Map<String, String>
    ): BaseResponse<SeasonsSeriesListResponse>

    /** 系列（series）下的投稿视频列表，返回结构与 x/space/arc/list 同构（stat 仅 view，无弹幕数） */
    @GET("x/series/archives")
    suspend fun getSeriesArchives(
        @Query("mid") mid: Long,
        @Query("series_id") seriesId: Long,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int,
        @Query("sort") sort: String = "desc",
        @Query("only_normal") onlyNormal: Boolean = true
    ): BaseResponse<UserDynamicResponse>

    /** 合集（season）下的视频列表，page 只带 total，翻页由调用方按总数计算（免签名） */
    @GET("x/polymer/web-space/seasons_archives_list")
    suspend fun getSeasonArchives(
        @Query("mid") mid: Long,
        @Query("season_id") seasonId: Long,
        @Query("sort_reverse") sortReverse: Boolean = false,
        @Query("page_num") page: Int,
        @Query("page_size") pageSize: Int,
        @Query("web_location") webLocation: String = "333.999"
    ): BaseResponse<SeasonArchivesResponse>

    /** 全部关注动态（网页版 v1，带 listOnlyfans 特性才能下发充电专属视频；登录态 Cookie 鉴权）。 */
    @GET("x/polymer/web-dynamic/v1/feed/all")
    suspend fun getAllDynamic(
        @Query("type") type: String = "video",
        @Query("timezone_offset") timezoneOffset: Int = -480,
        @Query("platform") platform: String = "web",
        @Query("features") features: String = DYNAMIC_V1_ALL_FEATURES,
        @Query("web_location") webLocation: String = "333.1365",
        @Query("page") page: Int = 1,
        @Query("offset") offset: String? = null
    ): BaseResponse<DynamicFeedResponse>

    /** 单 UP 动态流（网页版 v1，经 WBI + dm_img 签名并带 listOnlyfans 特性，含投稿/充电专属/动态视频）。 */
    @GET("x/polymer/web-dynamic/v1/feed/space")
    suspend fun getUpDynamicFeed(
        @QueryMap params: Map<String, String>
    ): BaseResponse<DynamicFeedResponse>

    @GET("x/space/wbi/acc/info")
    suspend fun getUserSpace(@QueryMap params: Map<String, String>): BaseResponse<UserSpaceInfo>

    @GET("x/space/acc/info")
    suspend fun getUserSpaceNoWbi(@Query("mid") mid: Long): BaseResponse<UserSpaceInfo>

    @GET("x/web-interface/index/top/feed/rcmd")
    suspend fun getRecommendList(
        @Query("fresh_idx") freshIdx: Int,
        @Query("ps") ps: Int,
        @Query("feed_version") feedVersion: String = "V1",
        @Query("fresh_type") freshType: Int = 3,
        @Query("plat") plat: Int = 1
    ): BaseResponse<RecommendListDataModel<VideoModel>>

    @GET("x/web-interface/popular")
    suspend fun getHotList(
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int
    ): BaseResponse<ListDataModel<VideoModel>>

    @GET("x/web-interface/dynamic/region")
    suspend fun getRegionLatestVideos(
        @Query("rid") rid: Int,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int
    ): BaseResponse<RegionVideoListWrapper>

    @GET("x/web-interface/view/detail")
    suspend fun getVideoDetail(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<VideoDetailModel>

    /** x/web-interface/view 的 data 是平铺视频对象（非 view/detail 的 View 嵌套），用 VideoView 解析。 */
    @GET("x/web-interface/view")
    suspend fun getVideoDetailByAid(
        @Query("aid") aid: Long
    ): BaseResponse<com.mytvb.model.video.detail.VideoView>

    @GET("x/player/pagelist")
    suspend fun getVideoPv(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<List<VideoPvModel>>

    @GET("x/player/online/total")
    suspend fun getOnlineTotal(
        @Query("bvid") bvid: String?,
        @Query("cid") cid: Long
    ): BaseResponse<OnlineTotalModel>

    @GET("x/player/playurl")
    suspend fun getVideoPlayInfo(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?,
        @Query("cid") cid: Long,
        @Query("qn") qn: Int = 80,
        @Query("fnval") fnval: Int = 4048,
        @Query("fourk") fourk: Int = 1,
        @Query("fnver") fnver: Int = 0,
        @Query("gaia_vtoken") gaiaVtoken: String? = null,
        @Query("try_look") tryLook: Int? = null
    ): BaseResponse<PlayInfoModel>

    @GET("x/player/wbi/playurl?voice_balance=1&gaia_source=pre-load&isGaiaAvoided=true")
    suspend fun getVideoPlayInfoWbi(
        @QueryMap params: Map<String, String>
    ): BaseResponse<PlayInfoModel>

    @GET("x/player/playurl")
    suspend fun getVideoPlayInfoTryLook(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?,
        @Query("cid") cid: Long,
        @Query("qn") qn: Int = 80,
        @Query("fnval") fnval: Int = 4048,
        @Query("fourk") fourk: Int = 1,
        @Query("fnver") fnver: Int = 0,
        @Query("try_look") tryLook: Int = 1
    ): BaseResponse<PlayInfoModel>

    @GET("x/player/wbi/playurl?voice_balance=1&gaia_source=pre-load&isGaiaAvoided=true")
    suspend fun getVideoPlayInfoWbiTryLook(
        @QueryMap params: Map<String, String>
    ): BaseResponse<PlayInfoModel>

    @GET("x/player/v2")
    suspend fun getPlayerInfo(
        @Query("aid") aid: Long?,
        @Query("bvid") bvid: String?,
        @Query("cid") cid: Long,
        @Query("ts") cacheBustTimestamp: Long? = null
    ): BaseResponse<PlayerInfoDataWrapper>

    @GET("x/player/videoshot")
    suspend fun getVideoSnapshot(
        @Query("aid") aid: Long?,
        @Query("bvid") bvid: String?,
        @Query("cid") cid: Long,
        @Query("index") index: Int = 1
    ): BaseResponse<VideoSnapshotData>

    @GET("x/player/wbi/v2")
    suspend fun getPlayerInfoWbi(
        @QueryMap params: Map<String, String>
    ): BaseResponse<PlayerInfoDataWrapper>

    @GET("x/web-interface/archive/related")
    suspend fun getRelated(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<List<VideoModel>>

    @POST("x/click-interface/web/heartbeat")
    @FormUrlEncoded
    suspend fun playVideoHeartbeat(
        @FieldMap params: Map<String, String>
    ): BaseResponse<String>

    @POST("x/click-interface/web/heartbeat")
    @FormUrlEncoded
    suspend fun playVideoHeartbeatSigned(
        @QueryMap queryParams: Map<String, String>,
        @FieldMap params: Map<String, String>
    ): BaseResponse<String>

    @POST("x/v2/history/report")
    @FormUrlEncoded
    suspend fun reportHistoryProgress(
        @FieldMap params: Map<String, String>
    ): BaseResponse<String>

    @POST("x/click-interface/click/web/h5")
    @FormUrlEncoded
    suspend fun reportVideoClickH5(
        @QueryMap queryParams: Map<String, String>,
        @FieldMap params: Map<String, String>
    ): BaseResponse<String>

    @GET("x/click-interface/click/now")
    suspend fun getServerTime(): BaseResponse<ServerTimeModel>

    @POST("x/web-interface/archive/like")
    @FormUrlEncoded
    suspend fun like(
        @FieldMap params: Map<String, String>
    ): BaseResponse<Int>

    @GET("x/web-interface/archive/has/like")
    suspend fun hasLike(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<Int>

    @GET("x/web-interface/archive/relation")
    suspend fun getArchiveRelation(
        @Query("aid") aid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<ArchiveRelationModel>

    @POST("x/web-interface/coin/add")
    @FormUrlEncoded
    suspend fun giveCoin(
        @FieldMap params: Map<String, String>
    ): BaseResponse<GiveCoinResultModel>

    @GET("x/web-interface/archive/coins")
    suspend fun hasGiveCoin(
        @Query("avid") avid: Long?,
        @Query("bvid") bvid: String?
    ): BaseResponse<CheckGiveCoinModel>

    @POST("x/web-interface/archive/like/triple")
    @FormUrlEncoded
    suspend fun tripleAction(
        @FieldMap params: Map<String, String>
    ): BaseResponse<TripleActionResultModel>

    @GET("x/web-interface/search/all/v2")
    suspend fun searchAll(
        @Query("keyword") keyword: String,
        @Query("platform") platform: String = "pc",
        @Query("highlight") highlight: Int = 1,
        @Query("page_size") pageSize: Int = 20,
        @Query("page") page: Int = 1
    ): BaseResponse<SearchAllResponseData>

    @GET("x/web-interface/wbi/search/all/v2")
    suspend fun searchAllWbi(
        @QueryMap params: Map<String, String>
    ): BaseResponse<SearchAllResponseData>

    @GET("x/web-interface/history/cursor")
    suspend fun getHistory(
        @Query("view_at") viewAt: Long,
        @Query("max") max: Long = 0,
        @Query("business") business: String = "",
        @Query("ps") ps: Int = 20
    ): BaseResponse<HistoryListResponse>

    @GET("x/web-interface/history/continuation")
    suspend fun getHistoryContinuation(
        @Query("his_exp") hisExp: Int = 1200
    ): BaseResponse<JsonObject>

    @POST("x/web-interface/feedback/dislike")
    @FormUrlEncoded
    suspend fun dislikeFeed(
        @QueryMap params: Map<String, String>,
        @FieldMap form: Map<String, String>
    ): BaseBaseResponse

    @GET("x/v2/history/toview")
    suspend fun getLaterWatch(): BaseResponse<LaterWatchWrapper>

    @POST("x/v2/history/toview/add")
    @FormUrlEncoded
    suspend fun addWatchLater(
        @Field("aid") aid: Long?,
        @Field("bvid") bvid: String?,
        @Field("csrf") csrf: String
    ): BaseBaseResponse

    @POST("x/v2/history/toview/del")
    @FormUrlEncoded
    suspend fun removeWatchLater(
        @Field("aid") aid: Long,
        @Field("csrf") csrf: String
    ): BaseBaseResponse

    @POST("x/v2/history/delete")
    @FormUrlEncoded
    suspend fun deleteHistoryRecord(
        @Field("kid") kid: String,
        @Field("csrf") csrf: String
    ): BaseBaseResponse

    @POST("x/relation/modify")
    @FormUrlEncoded
    suspend fun userRelationModify(
        @FieldMap params: Map<String, String>
    ): BaseBaseResponse

    @GET("x/relation")
    suspend fun checkUserRelation(
        @Query("fid") fid: String
    ): BaseResponse<CheckRelationModel>

    @GET("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
    suspend fun getSignInQrCode(
        @Query("source") source: String = "main-fe-header",
        @Query("web_location") webLocation: String = "333.1007",
        @Query("x-bili-locale-json") localeJson: String = "{\"c_locale\":{\"language\":\"zh\",\"region\":\"CN\"},\"always_translate\":true}",
        @Query("go_url") goUrl: String = "https://www.bilibili.com/"
    ): BaseResponse<ScanQrModel>

    @GET("https://passport.bilibili.com/x/passport-login/web/qrcode/poll")
    suspend fun checkSignInResult(
        @Query("qrcode_key") qrcodeKey: String,
        @Query("source") source: String = "main-fe-header",
        @Query("web_location") webLocation: String = "333.1007",
        @Query("x-bili-locale-json") localeJson: String = "{\"c_locale\":{\"language\":\"zh\",\"region\":\"CN\"},\"always_translate\":true}",
        @Query("b_ret") bRet: String = ""
    ): BaseResponse<SignInResultModel>

    @FormUrlEncoded
    @POST("https://passport.bilibili.com/x/passport-login/web/sso/list")
    suspend fun getSsoList(
        @Field("csrf") csrf: String
    ): BaseResponse<SsoListModel>

    @POST
    suspend fun setSso(
        @Url url: String,
        @Query("x-bili-locale-json") localeJson: String = "{\"c_locale\":{\"language\":\"zh\",\"region\":\"CN\"},\"always_translate\":true}",
        @Query("b_ret") bRet: String = ""
    ): BaseResponse<Any>

    @POST("x/v3/fav/resource/deal")
    @FormUrlEncoded
    suspend fun dealFavorite(
        @FieldMap params: Map<String, String>
    ): BaseResponse<CollectionResultModel>

    @GET("x/v2/fav/video/favoured")
    suspend fun checkFavorite(
        @Query("aid") aid: Long?
    ): BaseResponse<CheckFavoriteModel>

    @GET("x/v3/fav/folder/created/list-all")
    suspend fun getFavoriteFolders(
        @Query("up_mid") upMid: Long,
        @Query("type") type: Int = 2,
        @Query("rid") rid: Long? = null
    ): BaseResponse<FavoriteFoldersWrapper>

    @GET("x/v3/fav/folder/info")
    suspend fun getFavoriteFolderInfo(
        @Query("media_id") mediaId: Long
    ): BaseResponse<FolderDetailModel>

    @GET("x/v3/fav/resource/list")
    suspend fun getFavoriteFolderDetail(
        @Query("media_id") mediaId: Long,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int,
        @Query("order") order: String = "mtime",
        @Query("type") type: Int = 0,
        @Query("platform") platform: String = "web",
        @Query("jsonp") jsonp: String = "jsonp"
    ): BaseResponse<FavoriteFolderDetailWrapper>

    // ==================== 直播模块 API ====================

    @GET("https://api.live.bilibili.com/room/v1/Area/getList")
    suspend fun getLiveAreaList(): BaseResponse<List<LiveAreaCategoryParent>>

    @GET("https://api.live.bilibili.com/room/v1/Area/getRoomList")
    suspend fun getLiveAreaRoomList(
        @Query("parent_area_id") parentAreaId: Long,
        @Query("area_id") areaId: Long,
        @Query("page") page: Int,
        @Query("page_size") pageSize: Int = 30,
        @Query("sort_type") sortType: String = "online"
    ): BaseResponse<List<LiveRoomItem>>

    @GET("https://api.live.bilibili.com/xlive/web-interface/v1/index/getWebAreaList")
    suspend fun getWebAreaList(
        @Query("source_id") sourceId: Int = 2
    ): BaseResponse<LiveWebAreaWrapper>

    @GET("https://api.live.bilibili.com/xlive/web-interface/v1/second/getList")
    suspend fun getLiveCategoryDetailListSigned(
        @QueryMap params: Map<String, String>
    ): BaseResponse<LiveCategoryDetailListWrapper>

    @GET("x/live/web-interface/v1/second/recommend")
    suspend fun getRecommendLive(
        @Query("page") page: Int,
        @Query("page_size") pageSize: Int
    ): BaseResponse<LiveListWrapper>

    @GET("https://api.live.bilibili.com/xlive/web-interface/v1/index/getList")
    suspend fun getLiveHomeList(
        @Query("platform") platform: String = "web"
    ): BaseResponse<LiveListWrapper>
    
    @GET("https://api.live.bilibili.com/room/v1/Room/get_info")
    suspend fun getLiveRoomInfo(
        @Query("room_id") roomId: Long
    ): BaseResponse<JsonObject>

    @GET("https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo")
    suspend fun getLiveRoomPlayInfoV2(
        @QueryMap params: Map<String, String>
    ): BaseResponse<JsonObject>

    @GET("https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo")
    suspend fun getLiveDanmuInfoSigned(
        @QueryMap params: Map<String, String>
    ): BaseResponse<ChatRoomWrapper>

    @GET("https://api.live.bilibili.com/xlive/lottery-interface/v1/lottery/getLotteryInfoWeb")
    suspend fun getLiveLotteryInfoWeb(
        @QueryMap params: Map<String, String>
    ): BaseResponse<JsonObject>

    @POST("https://api.live.bilibili.com/xlive/web-room/v1/index/roomEntryAction")
    @FormUrlEncoded
    suspend fun liveRoomEntryAction(
        @QueryMap queryParams: Map<String, String>,
        @Field("room_id") roomId: String,
        @Field("platform") platform: String = "pc"
    ): BaseResponse<String>

    @POST("https://live-trace.bilibili.com/xlive/data-interface/v1/x25Kn/E")
    suspend fun getLiveHeartbeatKey(
        @QueryMap params: Map<String, String>
    ): BaseResponse<JsonObject>

    @POST("https://live-trace.bilibili.com/xlive/data-interface/v1/x25Kn/X")
    suspend fun sendLiveHeartbeatX(
        @QueryMap params: Map<String, String>
    ): BaseResponse<JsonObject>

    @GET("https://api.live.bilibili.com/xlive/web-room/v1/index/getIpInfo")
    suspend fun getLiveIpInfo(): BaseResponse<JsonObject>

    @GET("https://api.live.bilibili.com/xlive/web-room/v1/index/getInfoByUser")
    suspend fun getLiveInfoByUser(
        @Query("room_id") roomId: Long
    ): BaseResponse<JsonObject>

    @GET("https://api.live.bilibili.com/xlive/web-room/v1/dM/gethistory")
    suspend fun getLiveDanmuHistory(
        @Query("roomid") roomId: Long,
        @Query("room_type") roomType: Int = 0
    ): BaseResponse<JsonObject>

    // ==================== 互动视频 API ====================
    
    @GET("x/stein/edgeinfo_v2")
    suspend fun getInteractionVideoInfo(
        @Query("bvid") bvid: String,
        @Query("aid") aid: Long,
        @Query("graph_version") graphVersion: Long,
        @Query("edge_id") edgeId: Long = 0
    ): BaseResponse<InteractionModel>

    // ==================== 番剧模块 API ====================
    
    @GET("pgc/view/web/season")
    suspend fun getVideoEpisodes(
        @Query("season_id") seasonId: Long?,
        @Query("ep_id") epId: Long?
    ): Base2Response<EpisodesDetailModel>

    @GET("pgc/season/episode/web/info")
    suspend fun getPgcEpisodeInfo(
        @Query("ep_id") epId: Long
    ): BaseResponse<JsonObject>

    @GET("pgc/view/web/season/user/status")
    suspend fun getSeriesUserStatus(
        @Query("season_id") seasonId: Long?,
        @Query("ep_id") epId: Long?,
        @Query("ts") ts: Long = System.currentTimeMillis()
    ): Base2Response<CheckUserSeriesResult>

    @GET("pgc/web/season/section")
    suspend fun getVideoEpisodeSections(
        @Query("season_id") seasonId: Long
    ): Base2Response<SeasonSectionResult>

    @GET("pgc/season/web/related/recommend")
    suspend fun getRelatedRecommend(
        @Query("season_id") seasonId: Long
    ): BaseResponse<RelatedRecommendResult>

    @GET("pgc/player/web/v2/playurl")
    suspend fun getVideoPlayPgcInfo(
        @QueryMap params: Map<String, String>
    ): Base2Response<PgcV2Result>

    @GET("pgc/page/pc/bangumi/tab")
    suspend fun getAnimations(
        @Query("is_refresh") isRefresh: Int = 0,
        @Query("cursor") cursor: Long = 0
    ): BaseResponse<GetLaneWrapper>

    @GET("pgc/page/pc/cinema/tab")
    suspend fun getCinema(
        @Query("is_refresh") isRefresh: Int = 0,
        @Query("cursor") cursor: Long = 0
    ): BaseResponse<GetLaneWrapper>

    @GET("pgc/season/index/result")
    suspend fun getAllSeries(
        @QueryMap params: Map<String, String>
    ): BaseResponse<GetAllSeriesWrapper>

    @GET("x/v2/dm/web/seg.so")
    suspend fun getVideoComment(
        @Query("type") type: Int = 1,
        @Query("oid") oid: Long,
        @Query("pid") pid: Long,
        @Query("segment_index") segmentIndex: Int
    ): ResponseBody

    @GET("x/v2/dm/web/view")
    suspend fun getVideoCommentView(
        @Query("type") type: Int = 1,
        @Query("oid") oid: Long,
        @Query("pid") pid: Long
    ): ResponseBody

    @GET("x/v2/dm/wbi/web/seg.so")
    suspend fun getVideoCommentWbi(
        @QueryMap params: Map<String, String>
    ): ResponseBody

    @GET("pgc/web/timeline")
    suspend fun getSeriesTimeLine(
        @Query("types") type: Int = 1,
        @Query("before") before: Int = 6,
        @Query("after") after: Int = 6
    ): GetTimeLineWrapper

    @GET("x/space/bangumi/follow/list")
    suspend fun getMyFollowingSeries(
        @Query("type") type: Int,
        @Query("follow_status") followStatus: Int = 0,
        @Query("pn") page: Int,
        @Query("ps") pageSize: Int,
        @Query("vmid") vmid: Long,
        @Query("ts") ts: Long
    ): BaseResponse<MyFollowingResponseWrapper>

    @POST("pgc/web/follow/add")
    @FormUrlEncoded
    suspend fun followSeries(
        @Field("season_id") seasonId: Long,
        @Field("csrf") csrf: String
    ): BaseBaseResponse

    @POST("pgc/web/follow/del")
    @FormUrlEncoded
    suspend fun cancelFollowSeries(
        @Field("season_id") seasonId: Long,
        @Field("csrf") csrf: String
    ): BaseBaseResponse

    @GET("x/web-interface/web/channel/featured/list")
    suspend fun getVideoByChannel(
        @Query("channel_id") channelId: Long,
        @Query("filter_type") filterType: Int = 0,
        @Query("offset") offset: String = "",
        @Query("page_size") pageSize: Int = 30
    ): BaseResponse<GetVideoByChannelWrapper>

    // ==================== TV 登录 API ====================

    @FormUrlEncoded
    @POST("https://passport.bilibili.com/x/passport-tv-login/qrcode/auth_code")
    suspend fun generateTvQrCode(@FieldMap params: Map<String, String>): BaseResponse<TvQrCodeData>

    @FormUrlEncoded
    @POST("https://passport.bilibili.com/x/passport-tv-login/qrcode/poll")
    suspend fun pollTvQrCode(@FieldMap params: Map<String, String>): BaseResponse<TvPollData>

    companion object {
        /** 网页版 v1 全部动态 features（含 listOnlyfans + onlyfansAssetsV2 才能下发充电专属视频）。 */
        const val DYNAMIC_V1_ALL_FEATURES =
            "itemOpusStyle,listOnlyfans,opusBigCover,onlyfansVote,decorationCard,onlyfansAssetsV2,forwardListHidden,ugcDelete"

        /** 网页版 v1 单 UP 空间动态 features（含 listOnlyfans + onlyfansAssetsV2）。 */
        const val DYNAMIC_V1_SPACE_FEATURES =
            "itemOpusStyle,listOnlyfans,opusBigCover,onlyfansVote,forwardListHidden,decorationCard,commentsNewVersion,onlyfansAssetsV2,ugcDelete,onlyfansQaCard"
    }
}
