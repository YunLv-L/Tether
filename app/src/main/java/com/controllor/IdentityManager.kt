package com.tether.controller

import android.content.Context
import android.content.SharedPreferences
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 设备身份与链路管理。
 *
 * 设计要点：
 * 1. PC 为主动方：PC 广播 -> 手机 ACK -> PC 反向 TCP 握手（手机只做被动监听）。
 * 2. 握手完成后 TCP 连接常驻，双向 PING/PONG 保活，掉线自动标记离线。
 * 3. 已验证设备以 JSON 持久化，重启后可直接重连。
 * 4. start/stop 可重复调用，stop 会真正关闭 socket 并释放端口。
 */
class IdentityManager(private val context: Context) {

    companion object {
        private const val TAG = "IdentityManager"
        private const val PREF_NAME = "tether_identity"
        private const val KEY_VERIFIED = "verified_devices_v2"

        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val SOCKET_READ_TIMEOUT_MS = 45_000
    }

    // ===== 对外状态 =====
    private val _peers = MutableStateFlow<List<PeerInfo>>(emptyList())
    val peers: StateFlow<List<PeerInfo>> = _peers

    private val _verifiedPeers = MutableStateFlow<List<PeerInfo>>(emptyList())
    val verifiedPeers: StateFlow<List<PeerInfo>> = _verifiedPeers

    private val _running = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _running

    // ===== 内部状态 =====
    private val cache = ConcurrentHashMap<String, CachedPeer>()
    private val verified = ConcurrentHashMap<String, VerifiedPeer>()
    private val sessions = ConcurrentHashMap<String, Session>()

    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    private var jobs = mutableListOf<Job>()

    private val prefs: SharedPreferences by lazy {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    val machineCode: String by lazy { buildMachineCode() }
    val deviceName: String by lazy { Build.MODEL.ifBlank { "Android" } }

    // ================================================================
    //  生命周期
    // ================================================================
    @Synchronized
    fun start() {
        if (_running.value) return
        _running.value = true
        loadVerifiedDevices()

        val s = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = s
        jobs = mutableListOf(
            s.launch { udpServerLoop() },
            s.launch { tcpServerLoop() },
            s.launch { heartbeatLoop() }
        )
        Log.d(TAG, "启动，machineCode=$machineCode，已信任设备 ${verified.size} 台")
        publish()
    }

    @Synchronized
    fun stop() {
        if (!_running.value) return
        _running.value = false
        jobs.forEach { it.cancel() }
        jobs.clear()
        sessions.values.forEach { closeQuietly(it.socket) }
        sessions.clear()
        verified.values.forEach { it.isOnline = false }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        scope?.cancel()
        scope = null
        publish()
        Log.d(TAG, "已停止")
    }

    // ================================================================
    //  UDP：接收 PC 广播并单播 ACK
    // ================================================================
    private suspend fun udpServerLoop() {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
            }
            socket.bind(InetSocketAddress(Protocol.UDP_PORT))
            socket.soTimeout = 2000
            udpSocket = socket
            Log.d(TAG, "UDP 监听 ${Protocol.UDP_PORT}")

            val buffer = ByteArray(2048)
            while (_running.value) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                    val ip = packet.address?.hostAddress ?: continue
                    if (Protocol.isLoopback(ip)) continue
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (!text.startsWith("TETHER_AGENT|")) continue

                    val identity = parseIdentity(text, ip) ?: continue
                    if (identity.machineCode == machineCode) continue

                    cache[identity.machineCode] = CachedPeer(identity, System.currentTimeMillis())
                    sendAck(identity, ip)

                    // 已经信任过的设备直接触发一次重连
                    val known = verified[identity.machineCode]
                    if (known != null) {
                        known.ip = ip
                        known.lastSeen = System.currentTimeMillis()
                        if (!known.isOnline) ensureSession(known)
                    }
                    publish()
                } catch (_: SocketTimeoutException) {
                    // 正常，用于周期性检查退出条件
                } catch (e: IOException) {
                    if (_running.value) Log.w(TAG, "UDP 接收失败: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "UDP 服务启动失败", e)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            if (udpSocket === socket) udpSocket = null
        }
    }

    private fun sendAck(identity: IdentityPacket, targetIp: String) {
        try {
            val payload = "TETHER_ACK|$deviceName|$machineCode|${System.currentTimeMillis()}"
                .toByteArray(Charsets.UTF_8)
            DatagramSocket().use { socket ->
                socket.send(
                    DatagramPacket(
                        payload,
                        payload.size,
                        InetAddress.getByName(targetIp),
                        Protocol.UDP_PORT
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "发送 ACK 失败: ${e.message}")
        }
    }

    // ================================================================
    //  TCP：接受 PC 握手并保持长连接
    // ================================================================
    private suspend fun tcpServerLoop() {
        var server: ServerSocket? = null
        try {
            server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(Protocol.TCP_PORT))
            }
            serverSocket = server
            Log.d(TAG, "TCP 监听 ${Protocol.TCP_PORT}")

            while (_running.value) {
                val socket = try {
                    server.accept()
                } catch (e: SocketException) {
                    if (!_running.value) break else {
                        Log.w(TAG, "accept 失败: ${e.message}")
                        continue
                    }
                }
                scope?.launch { handleConnection(socket) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TCP 服务启动失败", e)
        } finally {
            try {
                server?.close()
            } catch (_: Exception) {
            }
            if (serverSocket === server) serverSocket = null
        }
    }

    private fun handleConnection(socket: Socket) {
        var session: Session? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            val first = reader.readLine()?.trim()
            if (first.isNullOrEmpty()) return

            when {
                first.startsWith("SYN|") -> session = handleHandshake(socket, reader, writer, first)
                first == "PING" || first.startsWith("PING|") -> {
                    writeLine(writer, "PONG|$deviceName|$machineCode")
                    Thread.sleep(50)
                }
                else -> {
                    writeLine(writer, "ERR|UNSUPPORTED")
                    Log.w(TAG, "未知请求: $first")
                }
            }
        } catch (e: Exception) {
            if (_running.value) Log.d(TAG, "连接结束: ${e.message}")
        }

        val active = session
        if (active == null) {
            closeQuietly(socket)
            return
        }
        readSession(active)
    }

    private fun handleHandshake(
        socket: Socket,
        reader: BufferedReader,
        writer: BufferedWriter,
        line: String
    ): Session? {
        val parts = line.split('|')
        if (parts.size < 2) {
            writeLine(writer, "REJECT|BAD_SYN")
            return null
        }
        val pcCode = parts[1].trim()
        val pcName = parts.getOrNull(2)?.trim().orEmpty().ifEmpty { "PC" }
        val ip = socket.inetAddress?.hostAddress ?: ""

        if (pcCode.isEmpty() || pcCode == machineCode) {
            writeLine(writer, "REJECT|BAD_IDENTITY")
            return null
        }

        // 只接受刚刚被发现（或已信任）的设备，避免局域网内任意主机直连
        val cached = cache[pcCode]
        val known = verified[pcCode]
        if (cached == null && known == null) {
            writeLine(writer, "REJECT|NOT_DISCOVERED")
            Log.w(TAG, "拒绝未发现设备握手: $pcCode ($ip)")
            return null
        }

        writeLine(writer, "SYN-ACK|$machineCode|$deviceName")

        val ack = reader.readLine()?.trim()
        if (ack == null || !ack.startsWith("ACK|")) {
            Log.w(TAG, "握手失败：未收到 ACK")
            return null
        }
        val ackCode = ack.split('|').getOrNull(1)?.trim()
        if (ackCode != machineCode) {
            writeLine(writer, "REJECT|BAD_ACK")
            Log.w(TAG, "握手失败：ACK 目标不匹配 ($ackCode)")
            return null
        }

        val peer = VerifiedPeer(
            machineCode = pcCode,
            ip = ip,
            deviceName = pcName,
            verifiedAt = known?.verifiedAt ?: System.currentTimeMillis(),
            lastSeen = System.currentTimeMillis(),
            isOnline = true
        )
        verified[pcCode] = peer
        cache.remove(pcCode)
        saveVerifiedDevices()

        // 同一台 PC 的旧连接先关掉，避免出现两条会话
        sessions.remove(pcCode)?.let { closeQuietly(it.socket) }
        val session = Session(peer, socket, reader, writer)
        sessions[pcCode] = session

        writeLine(writer, "CONNECTED|$deviceName|$machineCode")

        // 握手完成后切换为长连接读超时
        try {
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
        } catch (_: Exception) {
        }
        Log.d(TAG, "握手完成: $pcName ($pcCode)")
        publish()
        return session
    }

    private fun readSession(session: Session) {
        val socket = session.socket
        try {
            while (_running.value && !socket.isClosed) {
                val line = try {
                    session.reader.readLine()
                } catch (_: SocketTimeoutException) {
                    // 长时间无数据：主动 ping 一次探活
                    session.send("PING")
                    null
                }
                if (line == null) {
                    if (socket.isClosed) break
                    continue
                }
                val text = line.trim()
                if (text.isEmpty()) continue
                session.touch()
                when {
                    text.startsWith("PONG") -> Unit
                    text.startsWith("PING") -> session.send("PONG|$deviceName|$machineCode")
                    else -> Log.d(TAG, "会话消息: $text")
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "会话断开: ${e.message}")
        } finally {
            sessions.remove(session.peer.machineCode, session)
            closeQuietly(socket)
            if (_running.value) {
                session.peer.isOnline = false
                publish()
            }
        }
    }

    private fun ensureSession(peer: VerifiedPeer) {
        if (sessions.containsKey(peer.machineCode)) return
        // 手机不主动发起连接，等待 PC 重新握手；这里只记录一次日志
        Log.d(TAG, "等待 ${peer.deviceName} 重新连接")
    }

    // ================================================================
    //  心跳 / 离线判定
    // ================================================================
    private suspend fun heartbeatLoop() {
        while (_running.value) {
            delay(Protocol.HEARTBEAT_INTERVAL_MS)
            val now = System.currentTimeMillis()
            var changed = false

            sessions.values.forEach { session ->
                if (now - session.lastSeen > Protocol.PEER_TIMEOUT_MS) {
                    Log.d(TAG, "会话超时，关闭: ${session.peer.deviceName}")
                    closeQuietly(session.socket)
                    sessions.remove(session.peer.machineCode)
                    session.peer.isOnline = false
                    changed = true
                } else {
                    try {
                        session.send("PING")
                    } catch (e: Exception) {
                        closeQuietly(session.socket)
                        sessions.remove(session.peer.machineCode)
                        session.peer.isOnline = false
                        changed = true
                    }
                }
            }

            verified.values.forEach { peer ->
                if (!sessions.containsKey(peer.machineCode) && peer.isOnline &&
                    now - peer.lastSeen > Protocol.PEER_TIMEOUT_MS
                ) {
                    peer.isOnline = false
                    changed = true
                }
            }

            val expired = cache.filterValues { now - it.receivedAt > Protocol.DISCOVERY_TTL_MS }.keys
            if (expired.isNotEmpty()) {
                expired.forEach { cache.remove(it) }
                changed = true
            }
            if (changed) publish()
        }
    }

    // 兼容旧调用：手动触发一次对外宣告（可被 PC 的 ACK 逻辑识别）
    fun announce() {
        if (!_running.value) return
        scope?.launch {
            try {
                val payload = "TETHER|$deviceName|${primaryIp()}|$machineCode|${System.currentTimeMillis()}"
                    .toByteArray(Charsets.UTF_8)
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    localAddresses().forEach { ip ->
                        val target = Protocol.broadcastAddress(ip) ?: return@forEach
                        try {
                            socket.send(
                                DatagramPacket(
                                    payload,
                                    payload.size,
                                    InetAddress.getByName(target),
                                    Protocol.UDP_PORT
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "announce 失败: ${e.message}")
            }
        }
    }

    // ================================================================
    //  持久化
    // ================================================================
    private fun saveVerifiedDevices() {
        try {
            val array = JSONArray()
            verified.values.forEach { peer ->
                array.put(
                    JSONObject()
                        .put("machineCode", peer.machineCode)
                        .put("ip", peer.ip)
                        .put("deviceName", peer.deviceName)
                        .put("verifiedAt", peer.verifiedAt)
                )
            }
            prefs.edit().putString(KEY_VERIFIED, array.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "保存信任设备失败", e)
        }
    }

    private fun loadVerifiedDevices() {
        try {
            val raw = prefs.getString(KEY_VERIFIED, null) ?: return
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val code = obj.optString("machineCode")
                if (code.isEmpty()) continue
                verified[code] = VerifiedPeer(
                    machineCode = code,
                    ip = obj.optString("ip"),
                    deviceName = obj.optString("deviceName", "PC"),
                    verifiedAt = obj.optLong("verifiedAt", System.currentTimeMillis()),
                    lastSeen = 0,
                    isOnline = false
                )
            }
            Log.d(TAG, "载入信任设备 ${verified.size} 台")
        } catch (e: Exception) {
            Log.e(TAG, "读取信任设备失败", e)
        }
    }

    fun forget(machineCode: String) {
        sessions.remove(machineCode)?.let { closeQuietly(it.socket) }
        verified.remove(machineCode)
        saveVerifiedDevices()
        publish()
    }

    // ================================================================
    //  状态发布
    // ================================================================
    private fun publish() {
        val verifiedList = verified.values
            .map { it.toPeerInfo() }
            .sortedWith(compareByDescending<PeerInfo> { it.isOnline }.thenBy { it.deviceName })

        val verifiedCodes = verified.keys
        val cachedList = cache.values
            .filter { it.identity.machineCode !in verifiedCodes }
            .map { it.identity.toPeerInfo(false) }
            .sortedBy { it.deviceName }

        _verifiedPeers.value = verifiedList
        _peers.value = (verifiedList + cachedList).distinctBy { it.machineCode }
    }

    // ================================================================
    //  工具
    // ================================================================
    private fun writeLine(writer: BufferedWriter, line: String) {
        try {
            writer.write(line)
            writer.write("\n")
            writer.flush()
        } catch (_: Exception) {
        }
    }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }

    fun localAddresses(): List<String> {
        val result = mutableListOf<String>()
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (Protocol.isPrivateIpv4(host)) result.add(host)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "枚举网卡失败: ${e.message}")
        }
        return result.distinct()
    }

    private fun primaryIp(): String {
        localAddresses().firstOrNull()?.let { return it }
        // 退化方案：读取 WifiManager（部分机型 NetworkInterface 不可用时）
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val value = wifi.connectionInfo.ipAddress
            if (value != 0) {
                return "${value and 0xFF}.${value shr 8 and 0xFF}.${value shr 16 and 0xFF}.${value shr 24 and 0xFF}"
            }
        } catch (_: Exception) {
        }
        return "127.0.0.1"
    }

    private fun parseIdentity(text: String, sourceIp: String): IdentityPacket? {
        val parts = text.split('|')
        if (parts.size < 4) return null
        val code = parts[3].trim()
        if (code.isEmpty()) return null
        return IdentityPacket(
            deviceName = parts[1].ifBlank { "PC" },
            ip = parts[2].ifBlank { sourceIp },
            machineCode = code,
            timestamp = parts.getOrNull(4)?.toLongOrNull() ?: 0L
        )
    }

    private fun buildMachineCode(): String {
        return try {
            val raw = buildString {
                append(Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))
                append('|')
                append(Build.MODEL)
                append('|')
                append(Build.MANUFACTURER)
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(digest, Base64.NO_WRAP or Base64.URL_SAFE)
                .trimEnd('=')
                .take(16)
        } catch (e: Exception) {
            Log.w(TAG, "生成设备码失败，使用临时码", e)
            java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        }
    }

    // ================================================================
    //  数据结构
    // ================================================================
    private class Session(
        val peer: VerifiedPeer,
        val socket: Socket,
        val reader: BufferedReader,
        val writer: BufferedWriter
    ) {
        @Volatile
        var lastSeen: Long = System.currentTimeMillis()

        /** 心跳线程与读线程可能同时写同一个 BufferedWriter，必须串行化。 */
        fun send(line: String) {
            synchronized(this) {
                try {
                    writer.write(line)
                    writer.write("\n")
                    writer.flush()
                } catch (_: Exception) {
                }
            }
        }

        fun touch() {
            lastSeen = System.currentTimeMillis()
            peer.lastSeen = lastSeen
            peer.isOnline = true
        }
    }

    data class IdentityPacket(
        val deviceName: String,
        val ip: String,
        val machineCode: String,
        val timestamp: Long
    ) {
        fun toPeerInfo(isVerified: Boolean = false): PeerInfo = PeerInfo(
            machineCode = machineCode,
            ip = ip,
            deviceName = deviceName,
            isOnline = true,
            isVerified = isVerified,
            lastSeen = timestamp
        )
    }

    data class CachedPeer(val identity: IdentityPacket, val receivedAt: Long)

    class VerifiedPeer(
        val machineCode: String,
        @Volatile var ip: String,
        @Volatile var deviceName: String,
        val verifiedAt: Long,
        @Volatile var lastSeen: Long,
        @Volatile var isOnline: Boolean
    ) {
        fun toPeerInfo(): PeerInfo = PeerInfo(
            machineCode = machineCode,
            ip = ip,
            deviceName = deviceName,
            isOnline = isOnline,
            isVerified = true,
            lastSeen = lastSeen
        )
    }

    data class PeerInfo(
        val machineCode: String,
        val ip: String,
        val deviceName: String,
        val isOnline: Boolean,
        val isVerified: Boolean,
        val lastSeen: Long
    )
}