package com.hearwechat.ui

object CaptureDebugStore {
    @Volatile
    var lastMessage: String = "请先验证无障碍服务、通知读取、截图授权和模型目录接入。"

    @Volatile
    var lastAnalysis: String = "暂无分析结果"

    @Volatile
    var lastRawJson: String = "暂无原始 JSON"

    @Volatile
    var lastRawJsonPath: String = "暂无调试文件"

    @Volatile
    var nativeReady: Boolean = false

    @Volatile
    var vlmReady: Boolean = false
}
