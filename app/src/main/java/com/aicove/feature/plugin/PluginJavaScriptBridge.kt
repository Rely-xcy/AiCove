package com.aicove.feature.plugin

import android.webkit.JavascriptInterface

interface PluginJavaScriptBridge {
    @JavascriptInterface
    fun postMessage(payload: String)
}
