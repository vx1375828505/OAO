package com.ai.assistance.quro.provider

/**
 * [T-layer-decouple] Same-model retry ladder shared by chat and voice correction.
 * Speech used to read these delays off ChatViewModel.
 */
object AutoRetryDelays {
    val SEC: IntArray = intArrayOf(1, 2, 4)
}
