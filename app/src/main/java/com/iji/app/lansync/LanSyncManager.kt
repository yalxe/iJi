package com.iji.app.lansync

import android.content.Context
import android.util.Log
import com.iji.app.MainViewModel
import com.iji.app.data.db.DbProvider
import com.iji.app.data.repository.BackupRepository
import com.iji.app.data.repository.SettingsRepository
import com.iji.app.data.repository.TransactionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 电脑中枢（人生数据互通系统）局域网双向同步核心模块。
 *
 * 特点：
 * - 独立隔离在 lansync 包内，不侵入原版业务与数据库结构；
 * - 支持热点/Wi-Fi 换 IP 后 UDP 广播自动发现电脑（端口 18766）；
 * - 使用 32 位本机密钥（X-Sync-Token）鉴权，首次用 6 位一次性配对码安全交换；
 * - 同步流程：推送手机流水到电脑中枢自动合并去重 -> 拉回手机端缺失的官方补漏流水写入本机并联动余额。
 */
object LanSyncManager {

    private const val TAG = "LanSyncManager"
    private const val KEY_HOST = "lan_sync_host"
    private const val KEY_PORT = "lan_sync_port"
    private const val KEY_TOKEN = "lan_sync_token"
    private const val KEY_AUTO = "lan_sync_auto_on_launch"
    private const val KEY_LAST_AT = "lan_sync_last_at"

    private const val DEFAULT_PORT = 8765
    private const val UDP_DISCOVER_PORT = 18766
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val syncing = AtomicBoolean(false)

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(700, TimeUnit.MILLISECONDS)
            .readTimeout(1200, TimeUnit.MILLISECONDS)
            .build()
    }

    private val syncClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    data class Config(
        val host: String,
        val port: Int,
        val token: String,
        val autoOnLaunch: Boolean,
        val lastSyncAt: String,
    ) {
        val paired: Boolean get() = token.length >= 16
    }

    data class SyncOutcome(
        val success: Boolean,
        val message: String,
        val pushedInserted: Int = 0,
        val pushedMerged: Int = 0,
        val pulledMissing: Int = 0,
        val hostUsed: String = "",
    )

    fun loadConfig(context: Context): Config = Config(
        host = SettingsRepository.getString(context, KEY_HOST, ""),
        port = SettingsRepository.getInt(context, KEY_PORT, DEFAULT_PORT).let { if (it in 1..65535) it else DEFAULT_PORT },
        token = SettingsRepository.getString(context, KEY_TOKEN, ""),
        autoOnLaunch = SettingsRepository.getBoolean(context, KEY_AUTO, true),
        lastSyncAt = SettingsRepository.getString(context, KEY_LAST_AT, ""),
    )

    fun isPaired(context: Context): Boolean = loadConfig(context).paired

    fun isAutoEnabled(context: Context): Boolean {
        val cfg = loadConfig(context)
        return cfg.paired && cfg.autoOnLaunch
    }

    fun setAutoOnLaunch(context: Context, enabled: Boolean) {
        SettingsRepository.setBoolean(context, KEY_AUTO, enabled)
    }

    fun clearPairing(context: Context) {
        SettingsRepository.setString(context, KEY_TOKEN, "")
        SettingsRepository.setString(context, KEY_HOST, "")
        SettingsRepository.setString(context, KEY_LAST_AT, "")
    }

    private fun saveHostAndPort(context: Context, host: String, port: Int) {
        SettingsRepository.setString(context, KEY_HOST, host.trim())
        SettingsRepository.setInt(context, KEY_PORT, port)
    }

    private fun saveLastSyncNow(context: Context) {
        val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
        SettingsRepository.setString(context, KEY_LAST_AT, stamp)
    }

    /** 收集所有私网网卡广播地址（解决手机开热点时 255.255.255.255 错走蜂窝网卡问题）。 */
    private fun broadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    val brd = ia.broadcast
                    if (addr is Inet4Address && brd != null && addr.isSiteLocalAddress) {
                        targets += brd
                    }
                }
            }
        }
        runCatching { targets += InetAddress.getByName("255.255.255.255") }
        return targets.toList()
    }

    /** UDP 广播喊话发现电脑中枢，返回 (host, port) 候选列表。 */
    private fun discoverViaUdp(): List<Pair<String, Int>> {
        val found = LinkedHashSet<Pair<String, Int>>()
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket().apply {
                broadcast = true
                soTimeout = 450
            }
            val probe = "IJI_DISCOVER".toByteArray(Charsets.US_ASCII)
            for (brd in broadcastTargets()) {
                runCatching {
                    sock.send(DatagramPacket(probe, probe.size, brd, UDP_DISCOVER_PORT))
                }
            }
            val buf = ByteArray(256)
            val deadline = System.currentTimeMillis() + 550L
            while (System.currentTimeMillis() < deadline) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                } catch (_: Exception) {
                    break
                }
                val text = String(pkt.data, 0, pkt.length, Charsets.US_ASCII).trim()
                if (text.startsWith("IJI_HUB:")) {
                    val parts = text.split(":")
                    val port = parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_PORT
                    val advertisedIp = parts.getOrNull(2)?.trim().orEmpty()
                    val senderIp = pkt.address?.hostAddress.orEmpty()
                    if (senderIp.isNotBlank()) found += senderIp to port
                    if (advertisedIp.isNotBlank()) found += advertisedIp to port
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "UDP discovery skipped: ${e.message}")
        } finally {
            runCatching { sock?.close() }
        }
        return found.toList()
    }

    private fun checkHealth(host: String, port: Int): Boolean {
        val req = Request.Builder()
            .url("http://$host:$port/api/iji/health")
            .get()
            .build()
        return runCatching {
            probeClient.newCall(req).execute().use { resp ->
                resp.isSuccessful && (resp.body?.string()?.contains("life-data-iji-hub") == true)
            }
        }.getOrDefault(false)
    }

    /** 解析可用的电脑中枢地址：手动输入优先 -> 已记住地址 -> UDP 热点广播自动发现。 */
    private fun resolveHub(context: Context, manualHost: String = ""): Pair<String, Int>? {
        val cfg = loadConfig(context)
        val candidates = LinkedHashSet<Pair<String, Int>>()

        val trimmedManual = manualHost.trim().removePrefix("http://").removePrefix("https://").substringBefore("/")
        if (trimmedManual.isNotBlank()) {
            if (":" in trimmedManual) {
                val h = trimmedManual.substringBefore(":")
                val p = trimmedManual.substringAfter(":").toIntOrNull() ?: cfg.port
                if (h.isNotBlank()) candidates += h to p
            } else {
                candidates += trimmedManual to cfg.port
            }
        } else {
            if (cfg.host.isNotBlank()) {
                candidates += cfg.host to cfg.port
            }
            candidates.addAll(discoverViaUdp())
        }

        for ((h, p) in candidates) {
            if (checkHealth(h, p)) {
                saveHostAndPort(context, h, p)
                return h to p
            }
        }
        return null
    }

    /** 首次配对：用电脑中枢黑窗口显示的 6 位一次性配对码换取 32 位持久同步密钥。 */
    suspend fun pairWithComputer(
        context: Context,
        pairCode: String,
        manualHost: String = "",
    ): Result<String> = withContext(Dispatchers.IO) {
        val code = pairCode.trim()
        if (code.length < 4) {
            return@withContext Result.failure(IllegalArgumentException("请输入电脑黑窗口显示的 6 位配对码"))
        }
        val hub = resolveHub(context, manualHost)
            ?: return@withContext Result.failure(
                IllegalStateException("未在局域网发现电脑中枢。请确认：① 手机与电脑连在同一 Wi-Fi 或热点；② 电脑已双击「1_账单清洗与对账.bat」；若仍未发现可手动填入电脑 IP。")
            )
        val (host, port) = hub
        val payload = JSONObject().put("code", code).toString()
        val req = Request.Builder()
            .url("http://$host:$port/api/iji/pair")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        runCatching {
            syncClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (!resp.isSuccessful) {
                    val err = obj?.optString("error").orEmpty().ifBlank { "配对失败（HTTP ${resp.code}）" }
                    throw IllegalStateException(err)
                }
                val token = obj?.optString("token").orEmpty()
                if (token.length < 16) throw IllegalStateException("电脑返回了无效同步密钥")
                SettingsRepository.setString(context, KEY_TOKEN, token)
                SettingsRepository.setBoolean(context, KEY_AUTO, true)
                saveHostAndPort(context, host, port)
                "已成功配对电脑中枢（$host:$port）"
            }
        }
    }

    /** 执行一次完整的局域网双向同步。 */
    suspend fun syncNow(
        context: Context,
        viewModel: MainViewModel,
        manualHost: String = "",
        silent: Boolean = false,
    ): SyncOutcome {
        val cfg = loadConfig(context)
        if (!cfg.paired) {
            return SyncOutcome(false, "尚未配对电脑中枢")
        }
        if (!syncing.compareAndSet(false, true)) {
            return SyncOutcome(false, "正在同步中，请稍候")
        }
        try {
            val result = withContext(Dispatchers.IO) {
                val hub = resolveHub(context, manualHost)
                    ?: return@withContext Pair<SyncOutcome, String?>(
                        SyncOutcome(false, if (silent) "" else "未找到局域网内的电脑中枢，请先在电脑启动「1_账单清洗与对账.bat」"),
                        null,
                    )
                val (host, port) = hub

                val txRepo = TransactionRepository(DbProvider.database.transactionDao())
                val allTxs = txRepo.transactions.first()
                val phoneJsonStr = BackupRepository().toBackupJson(allTxs)

                val reqBody = JSONObject()
                    .put("transactions", JSONArray(phoneJsonStr))
                    .toString()
                val req = Request.Builder()
                    .url("http://$host:$port/api/iji/sync")
                    .header("X-Sync-Token", cfg.token)
                    .post(reqBody.toRequestBody(JSON_MEDIA))
                    .build()

                val respJson = syncClient.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val obj = runCatching { JSONObject(body) }.getOrNull()
                    if (!resp.isSuccessful) {
                        val err = obj?.optString("error").orEmpty().ifBlank { "同步失败（HTTP ${resp.code}）" }
                        return@withContext Pair<SyncOutcome, String?>(SyncOutcome(false, err, hostUsed = host), null)
                    }
                    obj ?: return@withContext Pair<SyncOutcome, String?>(
                        SyncOutcome(false, "电脑中枢返回格式异常", hostUsed = host),
                        null,
                    )
                }

                val pushedInserted = respJson.optInt("pushed_inserted", 0)
                val pushedMerged = respJson.optInt("pushed_merged", 0)
                val missingArr = respJson.optJSONArray("missing_transactions") ?: JSONArray()
                val missingStr = if (missingArr.length() > 0) missingArr.toString() else null

                Pair(
                    SyncOutcome(
                        success = true,
                        message = "",
                        pushedInserted = pushedInserted,
                        pushedMerged = pushedMerged,
                        pulledMissing = missingArr.length(),
                        hostUsed = host,
                    ),
                    missingStr,
                )
            }

            val (outcome, missingJson) = result
            if (!outcome.success) {
                return outcome
            }

            var actualImported = 0
            if (!missingJson.isNullOrBlank()) {
                val (okCnt, _) = withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine<Pair<Int, Int>> { cont ->
                        viewModel.importBackupJson(
                            jsonStr = missingJson,
                            fileName = "电脑中枢自动补漏",
                        ) { ok, fail ->
                            if (cont.isActive) cont.resume(ok to fail)
                        }
                    }
                }
                actualImported = okCnt
            }

            saveLastSyncNow(context)
            val summary = buildString {
                append("双向同步完成")
                val parts = mutableListOf<String>()
                if (outcome.pushedInserted > 0) parts += "上传新增 ${outcome.pushedInserted} 笔"
                if (outcome.pushedMerged > 0) parts += "合并 ${outcome.pushedMerged} 笔"
                if (actualImported > 0) parts += "补回漏记 ${actualImported} 笔"
                if (parts.isEmpty()) {
                    append("（两边已完全一致）")
                } else {
                    append("：")
                    append(parts.joinToString("，"))
                }
            }
            return outcome.copy(message = summary, pulledMissing = actualImported)
        } catch (e: Exception) {
            Log.w(TAG, "LAN sync failed", e)
            return SyncOutcome(false, if (silent) "" else "同步异常：${e.message ?: "连接失败"}")
        } finally {
            syncing.set(false)
        }
    }
}
