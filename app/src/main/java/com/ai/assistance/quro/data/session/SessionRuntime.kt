package com.ai.assistance.quro.data.session

import com.ai.assistance.quro.browser.BrowserTabPool

/**
 * [T-layer-decouple] Process-wide chat runtime the data, config and sandbox
 * layers may call without importing Compose UI.
 *
 * The live implementation is the chat ViewModel cache. Binding happens once
 * from application start, and again if that cache class loads first, so a
 * session delete or a config read never reaches into `ui.chat`.
 */
interface SessionRuntimePort {
    fun release(sessionId: String)
    val activeSessionId: String?
    fun liveBrowserTabPool(sessionId: String): BrowserTabPool?
}

object SessionRuntime {
    @Volatile
    private var bound: SessionRuntimePort? = null

    fun bind(port: SessionRuntimePort) {
        bound = port
    }

    fun isBound(): Boolean = bound != null

    private fun port(): SessionRuntimePort =
        bound ?: error("SessionRuntime is not bound")

    fun release(sessionId: String) {
        port().release(sessionId)
    }

    val activeSessionId: String?
        get() = port().activeSessionId

    fun liveBrowserTabPool(sessionId: String): BrowserTabPool? =
        port().liveBrowserTabPool(sessionId)
}
