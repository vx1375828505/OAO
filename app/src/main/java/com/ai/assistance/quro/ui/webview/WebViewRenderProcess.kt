package com.ai.assistance.quro.ui.webview

import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView

/** [T-layer-decouple] Existing UI call sites keep the old package. */
typealias WebViewRenderProcess = com.ai.assistance.quro.webview.WebViewRenderProcess

fun WebView.onRenderProcessGoneHandled(owner: String, detail: RenderProcessGoneDetail?): Boolean =
    WebViewRenderProcess.handle(owner, detail)
