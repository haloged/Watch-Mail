package com.wm.wearmail.update

import com.wm.wearmail.core.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 一条下载进度（节流后回调：约每 200ms 一次） */
data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    /** 是否走的 gh-proxy.com 加速线路 */
    val viaProxy: Boolean,
) {
    /** 0..100；服务端未提供总大小时返回 -1（UI 显示不确定进度） */
    val percent: Int
        get() = if (totalBytes > 0) {
            ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            -1
        }
}

/** 一次下载的结局 */
sealed interface DownloadResult {
    data class Success(val file: File) : DownloadResult

    /** [message] 为面向用户的简短文案；技术细节只进日志 */
    data class Failed(val message: String) : DownloadResult
}

/**
 * APK 下载器。
 *
 * 行为约定（由 [HttpApkDownloader] 实现）：
 * - 先直连下载；**连接失败、IO 失败或速度过慢**时自动切换 gh-proxy.com
 *   加速链接重试一次（候选序列见 [DownloadUrls.candidates]）；
 * - [onProgress] 在 IO 线程被调用（约每 200ms 一次），**调用方自行切回主线程**；
 * - 协程取消时中止并清理半成品文件。
 */
interface ApkDownloader {
    suspend fun download(
        url: String,
        target: File,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadResult
}

/**
 * 下载地址策略（纯函数，可单元测试）。
 *
 * 只保留两类来源：
 * 1. GitHub 官方直连地址（Release 资产原始 URL）；
 * 2. gh-proxy 加速地址（`https://gh-proxy.com/` + 原始 URL）。
 *
 * 实际下载顺序不是固定的：下载前会先分别对两类来源做小流量测速，
 * 由 [DownloadSourcePolicy.rank] 决定「直连优先」还是「加速源优先」。
 * （旧版本写死的第三方镜像源已移除，不再作为下载地址。）
 */
object DownloadUrls {

    /** 加速前缀（GitHub 官方直连超时/过慢时的加速源） */
    const val PROXY_PREFIX = "https://gh-proxy.com/"

    /** 是否属于可加速的 GitHub 链接（asset 会 302 到 objects.githubusercontent.com） */
    fun isAccelerable(url: String): Boolean =
        url.startsWith("https://github.com/") ||
            url.startsWith("https://objects.githubusercontent.com/") ||
            url.startsWith("https://release-assets.githubusercontent.com/")

    /**
     * 候选下载地址（原始优先级）：
     * 1. GitHub 原始地址（直连）；
     * 2. gh-proxy 加速（仅 GitHub 链接）。
     */
    fun candidates(url: String): List<String> {
        val list = mutableListOf<String>()
        if (url.isNotBlank()) list += url
        if (isAccelerable(url)) {
            val proxied = PROXY_PREFIX + url
            if (proxied !in list) list += proxied
        }
        return list
    }
}

/**
 * 下载源测速与排序策略（纯函数，可单元测试）。
 *
 * 需求：下载前先测 GitHub 官方直连与加速源的速度；直连连接超时、失败或过慢时
 * 切换到加速源。判定规则：
 * - `reachable`：HTTP 2xx 且确实读到数据；
 * - `fastEnough`：可达且平均速度不低于 [DownloadPolicy.MIN_SPEED_BYTES_PER_SEC]；
 * - 直连「快」→ 维持原顺序（直连第一，加速源作为下载中途变慢/失败的兜底）；
 * - 直连超时 / 失败 / 过慢 → 把可达的加速源排到第一（即使其速度也一般，
 *   总比已判定过慢的直连更值得先试）；
 * - 都没有可用探测结果 → 维持原顺序逐个尝试。
 */
object DownloadSourcePolicy {

    /** 测速最多读取的字节数：首 128KB 足以区分「能下」与「超时/极慢」 */
    const val PROBE_MAX_BYTES: Int = 128 * 1024

    /** 测速请求连接超时（直连被墙时尽快判定超时并切加速源） */
    const val PROBE_CONNECT_TIMEOUT_MS: Int = 4_000

    /** 测速请求读超时 */
    const val PROBE_READ_TIMEOUT_MS: Int = 4_000

    /** 单次测速的最长观察时间：到点仍未读满也按已读字节计速 */
    const val PROBE_MAX_DURATION_MS: Long = 2_500L

    /**
     * 单个源的测速结果。
     *
     * @param reachable HTTP 2xx 且读到至少 1 字节
     * @param bytesRead 测速窗口内实际读到的字节数
     * @param elapsedMillis 从发起连接到读完/中止的总耗时（至少 1ms，避免除零）
     */
    data class SourceProbe(
        val url: String,
        val reachable: Boolean,
        val bytesRead: Long,
        val elapsedMillis: Long,
    ) {
        /** 平均吞吐（字节/秒） */
        val speedBytesPerSec: Long
            get() = if (!reachable || elapsedMillis <= 0L) 0L else bytesRead * 1_000L / elapsedMillis

        /** 可达且速度达到可接受阈值 */
        val fastEnough: Boolean
            get() = reachable && speedBytesPerSec >= DownloadPolicy.MIN_SPEED_BYTES_PER_SEC
    }

    /**
     * 依据测速结果给出实际下载顺序。
     *
     * @param candidates 原始候选（第一个是 GitHub 直连，第二个通常是加速源）
     * @param probes url → 测速结果（缺失视为不可达）
     */
    fun rank(candidates: List<String>, probes: Map<String, SourceProbe>): List<String> {
        if (candidates.size <= 1) return candidates
        val direct = probes[candidates.first()]
        if (direct?.fastEnough == true) return candidates

        // 直连超时 / 失败 / 过慢：优先尝试可达的备用源（加速源）
        val fallback = candidates.drop(1).firstOrNull { probes[it]?.reachable == true }
        return if (fallback != null) {
            listOf(fallback) + candidates.filter { it != fallback }
        } else {
            candidates
        }
    }
}

/**
 * 下载行为参数与速度判定（纯函数，可单元测试）。
 *
 * 「过慢」的定义：观察窗口（默认 6 秒）内平均速度低于
 * [MIN_SPEED_BYTES_PER_SEC]（24 KB/s）—— 手表上一枚 3.5MB 的包
 * 若低于此速需要 2 分钟以上，不如直接走加速源。
 */
object DownloadPolicy {

    /** 观察窗口：每满一个窗口评估一次速度 */
    const val OBSERVE_WINDOW_MS = 6_000L

    /** 窗口内平均速度低于该值视为「过慢」，切换加速源 */
    const val MIN_SPEED_BYTES_PER_SEC = 24_000L

    const val CONNECT_TIMEOUT_MS = 8_000
    const val READ_TIMEOUT_MS = 12_000

    /** 进度回调节流间隔（避免每秒几十次重组） */
    const val PROGRESS_THROTTLE_MS = 200L

    const val USER_AGENT = "WearMail-Updater"

    /**
     * 当前窗口内速度是否过低。
     *
     * 用「窗口字节数 × 1000 < 最低速度 × 窗口毫秒数」的整数比较表达，
     * 窗口未满时不判定（连接建立与首包延迟不计入）。
     */
    fun isTooSlow(bytesInWindow: Long, windowMs: Long): Boolean =
        windowMs >= OBSERVE_WINDOW_MS &&
            bytesInWindow * 1000L < MIN_SPEED_BYTES_PER_SEC * windowMs
}

/**
 * [ApkDownloader] 的 HttpURLConnection 实现（零第三方依赖，与检查更新同款技术选型）。
 *
 * 实现要点：
 * - 每个候选地址下载到 `*.part` 半成品，成功后原子替换目标文件——中断/失败
 *   不会留下一个"看起来完整"的坏包被安装；
 * - 速度评估用滑动 checkpoint（每 6 秒一段），避免"先快后慢"被全局平均掩盖；
 * - 响应未提供 Content-Length（`-1`）时跳过完整性校验，进度按不确定态回调。
 */
class HttpApkDownloader : ApkDownloader {

    override suspend fun download(
        url: String,
        target: File,
        onProgress: (DownloadProgress) -> Unit,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val candidates = DownloadUrls.candidates(url)
        if (candidates.isEmpty()) return@withContext DownloadResult.Failed("下载地址为空，请稍后重试")

        // 下载前先对官方直连与加速源分别测速：直连超时/失败/过慢时把加速源排到第一
        val probes = probeAll(candidates)
        logProbeSummary(probes)
        val ranked = DownloadSourcePolicy.rank(candidates, probes)
        for ((index, candidate) in ranked.withIndex()) {
            val viaProxy = candidate.startsWith(DownloadUrls.PROXY_PREFIX)
            val ok = try {
                downloadFrom(candidate, target, viaProxy, onProgress)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Logs.w(TAG, "下载失败（proxy=$viaProxy）：${t.javaClass.simpleName}")
                false
            }
            if (ok) return@withContext DownloadResult.Success(target)
            // 失败/中途过慢 → 继续下一个候选（通常是另一个来源）
        }
        DownloadResult.Failed("下载失败，请检查网络连接后重试")
    }

    /**
     * 并发测速全部候选源（每个源只读首 [DownloadSourcePolicy.PROBE_MAX_BYTES] 字节）。
     *
     * 并发的原因：直连可能卡到连接超时（4 秒），串行会让总等待翻倍；
     * 两者同时探，最慢也只等一个探测超时。
     */
    private suspend fun probeAll(candidates: List<String>): Map<String, DownloadSourcePolicy.SourceProbe> =
        coroutineScope {
            candidates.map { candidate ->
                async { candidate to probeSource(candidate) }
            }.awaitAll().toMap()
        }

    /** 对单个源做小流量测速；超时/异常一律按「不可达」返回，不抛给上层 */
    private fun probeSource(url: String): DownloadSourcePolicy.SourceProbe {
        val viaProxy = url.startsWith(DownloadUrls.PROXY_PREFIX)
        val startedNs = System.nanoTime()
        val connection = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = DownloadSourcePolicy.PROBE_CONNECT_TIMEOUT_MS
                readTimeout = DownloadSourcePolicy.PROBE_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                // 只取开头一小段：支持 Range 的服务器直接 206 返回部分内容
                setRequestProperty("Range", "bytes=0-${DownloadSourcePolicy.PROBE_MAX_BYTES - 1}")
                setRequestProperty("User-Agent", DownloadPolicy.USER_AGENT)
            }
        } catch (t: Throwable) {
            Logs.d(TAG, "测速建连失败（proxy=$viaProxy）：${t.javaClass.simpleName}")
            return DownloadSourcePolicy.SourceProbe(url, reachable = false, bytesRead = 0L, elapsedMillis = 1L)
        }

        var bytesRead = 0L
        var reachable = false
        try {
            val code = connection.responseCode
            if (code in 200..299) {
                val deadlineNs = startedNs + DownloadSourcePolicy.PROBE_MAX_DURATION_MS * 1_000_000L
                val buffer = ByteArray(PROBE_BUFFER_BYTES)
                connection.inputStream.use { input ->
                    while (bytesRead < DownloadSourcePolicy.PROBE_MAX_BYTES && System.nanoTime() < deadlineNs) {
                        val want = minOf(
                            buffer.size.toLong(),
                            DownloadSourcePolicy.PROBE_MAX_BYTES - bytesRead,
                        ).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read < 0) break
                        bytesRead += read
                    }
                }
                reachable = bytesRead > 0L
            } else {
                Logs.d(TAG, "测速响应异常 HTTP $code（proxy=$viaProxy）")
            }
        } catch (t: Throwable) {
            // 直连被墙常见表现为连接/读取超时：这里只记类型，按不可达处理
            Logs.d(TAG, "测速失败（proxy=$viaProxy）：${t.javaClass.simpleName}")
        } finally {
            runCatching { connection.disconnect() }
        }
        val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
        return DownloadSourcePolicy.SourceProbe(
            url = url,
            reachable = reachable,
            bytesRead = bytesRead,
            elapsedMillis = elapsedMs,
        )
    }

    /** 记录各源测速结果（只含来源类型与数值，不含任何敏感信息） */
    private fun logProbeSummary(probes: Map<String, DownloadSourcePolicy.SourceProbe>) {
        for (probe in probes.values) {
            val kind = if (probe.url.startsWith(DownloadUrls.PROXY_PREFIX)) "加速源" else "官方直连"
            Logs.i(
                TAG,
                "下载前测速 $kind：reachable=${probe.reachable} " +
                    "${probe.bytesRead}B/${probe.elapsedMillis}ms ≈${probe.speedBytesPerSec}B/s",
            )
        }
    }

    /** 从单个地址下载完整文件；返回是否成功。半成品与连接在内部清理。 */
    private suspend fun downloadFrom(
        url: String,
        target: File,
        viaProxy: Boolean,
        onProgress: (DownloadProgress) -> Unit,
    ): Boolean {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = DownloadPolicy.CONNECT_TIMEOUT_MS
            readTimeout = DownloadPolicy.READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", DownloadPolicy.USER_AGENT)
        }
        val part = File(target.absolutePath + PART_SUFFIX)
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                Logs.w(TAG, "下载响应异常 HTTP $code（proxy=$viaProxy）")
                return false
            }
            val total = connection.contentLengthLong
            target.parentFile?.mkdirs()

            val buffer = ByteArray(BUFFER_BYTES)
            var downloaded = 0L
            var lastNotifyNs = 0L
            var checkpointAtNs = System.nanoTime()
            var checkpointBytes = 0L

            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        val nowNs = System.nanoTime()
                        val windowMs = (nowNs - checkpointAtNs) / 1_000_000
                        if (DownloadPolicy.isTooSlow(downloaded - checkpointBytes, windowMs)) {
                            Logs.i(TAG, "下载速度过慢（proxy=$viaProxy），切换重试")
                            return false
                        }
                        if (windowMs >= DownloadPolicy.OBSERVE_WINDOW_MS) {
                            checkpointAtNs = nowNs
                            checkpointBytes = downloaded
                        }
                        if ((nowNs - lastNotifyNs) / 1_000_000 >= DownloadPolicy.PROGRESS_THROTTLE_MS) {
                            lastNotifyNs = nowNs
                            onProgress(DownloadProgress(downloaded, total, viaProxy))
                        }
                    }
                    output.flush()
                }
            }

            // 服务端给了总大小时校验完整性（断流会在这里被拦下）
            if (total > 0 && downloaded != total) {
                Logs.w(TAG, "下载不完整：$downloaded/$total（proxy=$viaProxy）")
                return false
            }
            target.delete()
            if (!part.renameTo(target)) {
                // 极罕见（跨分区等）：回退为复制
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            onProgress(DownloadProgress(downloaded, if (total > 0) total else downloaded, viaProxy))
            Logs.i(TAG, "下载完成 ${downloaded}B（proxy=$viaProxy）")
            return true
        } catch (t: CancellationException) {
            runCatching { part.delete() }
            throw t
        } catch (t: IOException) {
            Logs.w(TAG, "下载 IO 失败（proxy=$viaProxy）：${t.javaClass.simpleName}")
            return false
        } finally {
            runCatching { part.delete() } // 成功路径上 part 已被 rename，delete 无副作用
            runCatching { connection.disconnect() }
        }
    }

    companion object {
        private const val TAG = "ApkDownloader"
        private const val BUFFER_BYTES = 16 * 1024
        private const val PART_SUFFIX = ".part"

        /** 测速读缓冲（小于总测速上限即可，8KB 一读便于尽快命中时间窗） */
        private const val PROBE_BUFFER_BYTES = 8 * 1024
    }
}
