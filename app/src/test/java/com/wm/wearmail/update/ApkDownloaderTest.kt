package com.wm.wearmail.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用内下载策略的单元测试（纯函数部分）。
 *
 * 覆盖：加速候选生成（gh-proxy 前缀）、速度过慢判定（滑动窗口阈值）、
 * 进度百分比（含总大小未知的 -1 不确定态）、Release 说明清洗。
 */
class ApkDownloaderTest {

    // ---------------- DownloadUrls：候选来源（官方直连 + 加速源） ----------------

    @Test
    fun `github 链接候选为官方直连与加速源`() {
        val url = "https://github.com/haloged/Watch-Mail/releases/download/v1.2.5/wearmail-release.apk"
        assertEquals(
            listOf(url, DownloadUrls.PROXY_PREFIX + url),
            DownloadUrls.candidates(url),
        )
    }

    @Test
    fun `非 github 链接只有原始地址（不拼代理）`() {
        val url = "https://example.com/app.apk"
        assertEquals(listOf(url), DownloadUrls.candidates(url))
        assertFalse(DownloadUrls.isAccelerable(url))
    }

    @Test
    fun `已移除硬编码第三方镜像源`() {
        val url = "https://github.com/haloged/Watch-Mail/releases/download/v1.2.5/wearmail-release.apk"
        val candidates = DownloadUrls.candidates(url)
        assertTrue(candidates.none { it.contains("rains3.com") })
        assertEquals(url, candidates.first())
        assertEquals(2, candidates.size)
    }

    // ---------------- DownloadSourcePolicy：下载前测速排序 ----------------

    private fun probe(url: String, reachable: Boolean, bytes: Long, ms: Long) =
        DownloadSourcePolicy.SourceProbe(url, reachable, bytes, ms)

    @Test
    fun `直连速度达标时直连优先`() {
        val direct = "https://github.com/a/app.apk"
        val proxy = DownloadUrls.PROXY_PREFIX + direct
        val ranked = DownloadSourcePolicy.rank(
            listOf(direct, proxy),
            mapOf(
                direct to probe(direct, reachable = true, bytes = 100_000, ms = 1_000), // 100KB/s
                proxy to probe(proxy, reachable = true, bytes = 300_000, ms = 1_000),
            ),
        )
        assertEquals(listOf(direct, proxy), ranked)
    }

    @Test
    fun `直连连接超时或失败时加速源排第一`() {
        val direct = "https://github.com/a/app.apk"
        val proxy = DownloadUrls.PROXY_PREFIX + direct
        val ranked = DownloadSourcePolicy.rank(
            listOf(direct, proxy),
            mapOf(
                direct to probe(direct, reachable = false, bytes = 0, ms = 4_000),
                proxy to probe(proxy, reachable = true, bytes = 20_000, ms = 1_000),
            ),
        )
        assertEquals(listOf(proxy, direct), ranked)
    }

    @Test
    fun `直连过慢（低于阈值）时切换加速源`() {
        val direct = "https://github.com/a/app.apk"
        val proxy = DownloadUrls.PROXY_PREFIX + direct
        val ranked = DownloadSourcePolicy.rank(
            listOf(direct, proxy),
            mapOf(
                direct to probe(direct, reachable = true, bytes = 10_000, ms = 1_000), // 10KB/s < 24KB/s
                proxy to probe(proxy, reachable = true, bytes = 50_000, ms = 1_000),
            ),
        )
        assertEquals(listOf(proxy, direct), ranked)
    }

    @Test
    fun `两个源都不可用时保持原始顺序兜底`() {
        val direct = "https://github.com/a/app.apk"
        val proxy = DownloadUrls.PROXY_PREFIX + direct
        val ranked = DownloadSourcePolicy.rank(
            listOf(direct, proxy),
            mapOf(
                direct to probe(direct, reachable = false, bytes = 0, ms = 4_000),
                proxy to probe(proxy, reachable = false, bytes = 0, ms = 100),
            ),
        )
        assertEquals(listOf(direct, proxy), ranked)
    }

    // ---------------- DownloadPolicy：速度判定 ----------------

    @Test
    fun `窗口未满时不判过慢（连接与首包延迟不计入）`() {
        assertFalse(DownloadPolicy.isTooSlow(bytesInWindow = 0, windowMs = 5_000))
        assertFalse(DownloadPolicy.isTooSlow(bytesInWindow = 0, windowMs = 5_999))
    }

    @Test
    fun `窗口内速度低于阈值判过慢`() {
        // 6 秒只下了 100KB（约 17KB/s < 24KB/s）
        assertTrue(DownloadPolicy.isTooSlow(bytesInWindow = 100_000, windowMs = 6_000))
    }

    @Test
    fun `窗口内速度正常不判过慢`() {
        // 6 秒 300KB（50KB/s）
        assertFalse(DownloadPolicy.isTooSlow(bytesInWindow = 300_000, windowMs = 6_000))
        // 恰好处在阈值（24KB/s × 6s = 144000B）不算过慢（用 < 而非 <=）
        assertFalse(DownloadPolicy.isTooSlow(bytesInWindow = 144_000, windowMs = 6_000))
    }

    // ---------------- DownloadProgress：百分比 ----------------

    @Test
    fun `百分比计算与未知总大小`() {
        assertEquals(50, DownloadProgress(50, 100, viaProxy = false).percent)
        assertEquals(100, DownloadProgress(90, 90, viaProxy = false).percent)
        // 总大小未知（服务端未给 Content-Length）
        assertEquals(-1, DownloadProgress(50, -1, viaProxy = false).percent)
        // 防御：下载字节超总数（服务端给了错误长度）时不越界
        assertEquals(100, DownloadProgress(120, 100, viaProxy = false).percent)
    }

    // ---------------- ReleaseNotes：更新日志清洗 ----------------

    @Test
    fun `清洗 Markdown 标记保留可读文本`() {
        val raw = "### 新增\n- **下载**直连\n- 修复崩溃\n\n\n更多"
        assertEquals(
            "新增\n· 下载直连\n· 修复崩溃\n\n更多",
            ReleaseNotes.toDisplayText(raw),
        )
    }

    @Test
    fun `空白说明返回空串且不 panic`() {
        assertEquals("", ReleaseNotes.toDisplayText(""))
        assertEquals("", ReleaseNotes.toDisplayText("   \n\t  "))
    }

    @Test
    fun `超长说明截断并加省略号`() {
        val raw = "A".repeat(3_000)
        val out = ReleaseNotes.toDisplayText(raw, maxChars = 100)
        assertEquals(101, out.length) // 100 + 省略号
        assertTrue(out.endsWith("…"))
    }
}
