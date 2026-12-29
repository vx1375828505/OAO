package com.ai.assistance.quro.sandbox.mirror

enum class MirrorCategory(
    val key: String,
    val displayName: String,
    val configPath: String,
) {
    ALPINE("alpine", "Alpine APK", "etc/apk/repositories"),
    PIP("pip", "Python pip", "etc/pip/pip.conf"),
    NPM("npm", "Node.js npm", "root/.npmrc");
}

data class MirrorEntry(
    val id: String,
    val name: String,
    val baseURL: String,
    val testURL: String,
    val category: MirrorCategory,
    val region: String,
    val isOfficial: Boolean = false,
)

data class MirrorTestResult(
    val mirror: MirrorEntry,
    val latencyMs: Int?,
    val error: String? = null,
) {
    val isSuccess: Boolean get() = latencyMs != null
}

object MirrorCatalog {
    private const val ALPINE_PROBE = "v3.21/main/aarch64/APKINDEX.tar.gz"

    private fun alpine(id: String, name: String, url: String, region: String, official: Boolean = false) =
        MirrorEntry("alpine.$id", name, url, url + ALPINE_PROBE, MirrorCategory.ALPINE, region, official)

    private fun pip(id: String, name: String, url: String, region: String, official: Boolean = false) =
        MirrorEntry("pip.$id", name, url, url, MirrorCategory.PIP, region, official)

    private fun npm(id: String, name: String, url: String, region: String, official: Boolean = false) =
        MirrorEntry("npm.$id", name, url, url, MirrorCategory.NPM, region, official)

    val alpineMirrors = listOf(
        alpine("official", "Official CDN", "https://dl-cdn.alpinelinux.org/alpine/", "Global", official = true),
        alpine("tuna", "Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn/alpine/", "China"),
        alpine("aliyun", "Alibaba", "https://mirrors.aliyun.com/alpine/", "China"),
        alpine("ustc", "USTC", "https://mirrors.ustc.edu.cn/alpine/", "China"),
        alpine("huawei", "Huawei", "https://repo.huaweicloud.com/alpine/", "China"),
        alpine("tencent", "Tencent", "https://mirrors.cloud.tencent.com/alpine/", "China"),
        alpine("leaseweb", "LEASEWEB UK", "https://mirror.leaseweb.com/alpine/", "Europe"),
        alpine("rwth", "RWTH Germany", "https://ftp.halifax.rwth-aachen.de/alpine/", "Europe"),
        alpine("jaist", "JAIST Japan", "https://ftp.jaist.ac.jp/pub/Linux/alpine/", "Asia"),
        alpine("kakao", "Kakao Korea", "https://mirror.kakao.com/alpine/", "Asia"),
    )

    val pipMirrors = listOf(
        pip("official", "Official PyPI", "https://pypi.org/simple/", "Global", official = true),
        pip("tuna", "Tsinghua TUNA", "https://pypi.tuna.tsinghua.edu.cn/simple/", "China"),
        pip("aliyun", "Alibaba", "https://mirrors.aliyun.com/pypi/simple/", "China"),
        pip("ustc", "USTC", "https://mirrors.ustc.edu.cn/pypi/web/simple/", "China"),
        pip("huawei", "Huawei", "https://repo.huaweicloud.com/repository/pypi/simple/", "China"),
        pip("tencent", "Tencent", "https://mirrors.cloud.tencent.com/pypi/simple/", "China"),
    )

    val npmMirrors = listOf(
        npm("official", "Official npm", "https://registry.npmjs.org/", "Global", official = true),
        npm("npmmirror", "npmmirror", "https://registry.npmmirror.com/", "China"),
        npm("huawei", "Huawei", "https://repo.huaweicloud.com/repository/npm/", "China"),
        npm("tencent", "Tencent", "https://mirrors.cloud.tencent.com/npm/", "China"),
    )

    val allMirrors: List<MirrorEntry> = alpineMirrors + pipMirrors + npmMirrors

    fun mirrors(category: MirrorCategory): List<MirrorEntry> = when (category) {
        MirrorCategory.ALPINE -> alpineMirrors
        MirrorCategory.PIP -> pipMirrors
        MirrorCategory.NPM -> npmMirrors
    }

    fun findByBaseURL(baseURL: String): MirrorEntry? =
        allMirrors.firstOrNull { it.baseURL == baseURL }

    fun findById(id: String): MirrorEntry? =
        allMirrors.firstOrNull { it.id == id }

    fun categoryFromKey(key: String): MirrorCategory? =
        MirrorCategory.entries.firstOrNull { it.key == key }
}
