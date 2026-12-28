package com.mytvb.ui.dialog

/**
 * 账号切换弹窗的行数据（纯界面层模型，不依赖网络层；
 * 账号数据的读取/切换/移除逻辑由持有者负责，经回调交付）。
 */
data class AccountRowUiModel(
    val mid: Long,
    val uname: String,
    val faceUrl: String,
    val isCurrent: Boolean
)
