package com.ai.assistance.quro.sandbox.mirror

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * [T-layer-decouple] Mirror prefs and rootfs config writes. Kernel boot calls
 * this instead of the settings ViewModel.
 */
object MirrorRuntime {
    private const val TAG = "MirrorRuntime"
    const val PREFS = "mirror_settings"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun selectedMirror(context: Context, category: MirrorCategory): MirrorEntry? {
        val savedUrl = prefs(context).getString("mirror.selected.${category.key}", null) ?: return null
        return MirrorCatalog.findByBaseURL(savedUrl)
    }

    fun useCustom(context: Context, category: MirrorCategory): Boolean =
        prefs(context).getBoolean("mirror.useCustom.${category.key}", false)

    fun applyAllActiveMirrors(context: Context) {
        for (category in MirrorCategory.entries) {
            if (useCustom(context, category) && selectedMirror(context, category) != null) {
                applyMirror(context, category)
            }
        }
    }

    fun autoDetectOnceIfNeeded(context: Context, onApplied: (() -> Unit)? = null) {
        val p = prefs(context)
        if (!p.getBoolean("rootfs.freshInstall", false)) return
        p.edit().remove("rootfs.freshInstall").apply()
        Log.i(TAG, "Fresh rootfs detected — running auto mirror detection")

        scope.launch {
            val detected = MirrorCategory.entries.associateWith { cat ->
                MirrorCatalog.mirrors(cat).map { mirror ->
                    async { testMirror(mirror) }
                }.awaitAll().sortedWith(latencyComparator)
            }
            withContext(Dispatchers.Main) {
                for (cat in MirrorCategory.entries) {
                    val fastest = detected[cat]?.firstOrNull { it.isSuccess } ?: continue
                    // Same as the settings speed test: a category with no prior
                    // selection records the fastest success, official included.
                    if (selectedMirror(context, cat) == null) {
                        persistSelection(context, cat, fastest.mirror, useCustom(context, cat))
                    }
                    if (fastest.mirror.isOfficial) continue
                    persistSelection(context, cat, fastest.mirror, useCustom = true)
                    applyMirror(context, cat, fastest.mirror)
                }
                Log.i(TAG, "Auto mirror detection applied")
                onApplied?.invoke()
            }
        }
    }

    fun persistSelection(
        context: Context,
        category: MirrorCategory,
        mirror: MirrorEntry?,
        useCustom: Boolean,
    ) {
        val editor = prefs(context).edit()
        if (mirror != null) {
            editor.putString("mirror.selected.${category.key}", mirror.baseURL)
        }
        editor.putBoolean("mirror.useCustom.${category.key}", useCustom)
        editor.apply()
    }

    fun applyMirror(context: Context, category: MirrorCategory, mirror: MirrorEntry? = selectedMirror(context, category)) {
        val chosen = mirror ?: return
        val dataDir = rootfsDataDir(context)
        val configFile = File(dataDir, category.configPath)
        val bakFile = File(dataDir, category.configPath + ".bak")

        try {
            if (!bakFile.exists() && configFile.exists()) {
                configFile.copyTo(bakFile, overwrite = false)
                Log.i(TAG, "Backed up ${category.configPath} -> .bak")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to backup ${category.configPath}: ${e.message}")
        }

        val content = when (category) {
            MirrorCategory.ALPINE ->
                "${chosen.baseURL}v3.21/main\n${chosen.baseURL}v3.21/community\n"
            MirrorCategory.PIP -> {
                val host = try { URI(chosen.baseURL).host ?: "" } catch (_: Exception) { "" }
                """
                [global]
                break-system-packages = true
                index-url = ${chosen.baseURL}
                trusted-host = $host

                """.trimIndent()
            }
            MirrorCategory.NPM -> "registry=${chosen.baseURL}\n"
        }

        try {
            configFile.parentFile?.mkdirs()
            configFile.writeText(content)
            Log.i(TAG, "Applied mirror ${chosen.name} to ${category.configPath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write ${category.configPath}: ${e.message}")
        }
    }

    fun restoreOfficial(context: Context, category: MirrorCategory) {
        val dataDir = rootfsDataDir(context)
        val configFile = File(dataDir, category.configPath)
        val bakFile = File(dataDir, category.configPath + ".bak")

        if (!bakFile.exists()) {
            Log.i(TAG, "No .bak for ${category.configPath}, skipping restore")
            return
        }
        try {
            if (configFile.exists()) configFile.delete()
            bakFile.copyTo(configFile, overwrite = true)
            Log.i(TAG, "Restored ${category.configPath} from .bak")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to restore ${category.configPath}: ${e.message}")
        }
    }

    private val latencyComparator = Comparator<MirrorTestResult> { a, b ->
        when {
            a.latencyMs != null && b.latencyMs != null -> a.latencyMs.compareTo(b.latencyMs)
            a.latencyMs != null && b.latencyMs == null -> -1
            a.latencyMs == null && b.latencyMs != null -> 1
            else -> 0
        }
    }

    private fun testMirror(mirror: MirrorEntry): MirrorTestResult {
        return try {
            val req = Request.Builder()
                .url(mirror.testURL)
                .head()
                .build()
            val start = System.nanoTime()
            httpClient.newCall(req).execute().use { resp ->
                val elapsedMs = ((System.nanoTime() - start) / 1_000_000L).toInt()
                if (resp.code >= 400) {
                    MirrorTestResult(mirror, null, "HTTP ${resp.code}")
                } else {
                    MirrorTestResult(mirror, elapsedMs, null)
                }
            }
        } catch (e: Exception) {
            MirrorTestResult(mirror, null, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun rootfsDataDir(context: Context): File =
        File(context.applicationContext.filesDir, "alpine-rootfs")
}
