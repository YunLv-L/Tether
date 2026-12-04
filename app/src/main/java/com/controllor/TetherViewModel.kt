package com.tether.controller

import android.content.Context
import android.content.SharedPreferences
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

data class DeviceInfo(
    val id: String,
    val ip: String,
    val name: String = "未知设备",
    val isManual: Boolean = false,
    val note: String = "",
    val isOnline: Boolean = true,
    val machineCode: String = ""
) {
    fun getDisplayName(): String = note.ifEmpty { name }

    override fun toString(): String = "$ip ($name)"
}

/**
 * 设备列表与操作入口。
 *
 * 数据来源：
 *  - IdentityManager：在线/已验证的 PC（权威来源）
 *  - 局域网扫描：主动探测 5556 端口的补充结果
 *  - 手动添加：用户手输 IP
 */
class TetherViewModel : ViewModel() {

    companion object {
        private const val TAG = "TetherViewModel"
        private const val PREF_NAME = "tether_devices_v2"
        private const val KEY_MANUAL = "manual_devices"
        private const val KEY_QUALITY = "quality"
        private const val SCAN_TIMEOUT_MS = 400
        private const val SCAN_CONCURRENCY = 32
    }

    private val _devices = MutableStateFlow<List<DeviceInfo>>(emptyList())
    val devices: StateFlow<List<DeviceInfo>> = _devices

    private val _selectedDevice = MutableStateFlow<DeviceInfo?>(null)
    val selectedDevice: StateFlow<DeviceInfo?> = _selectedDevice

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning

    private val _statusMessage = MutableStateFlow("")
    val statusMessage: StateFlow<String> = _statusMessage

    private val _scanProgress = MutableStateFlow("0/254")
    val scanProgress: StateFlow<String> = _scanProgress

    private val _isDebugMode = MutableStateFlow(false)
    val isDebugMode: StateFlow<Boolean> = _isDebugMode

    private val _debugInfo = MutableStateFlow("")
    val debugInfo: StateFlow<String> = _debugInfo

    private val _quality = MutableStateFlow(1)
    val quality: StateFlow<Int> = _quality

    private var prefs: SharedPreferences? = null
    private var appContext: Context? = null
    private var nsdManager: NsdManager? = null
    private var scanJob: Job? = null
    private var initialized = false

    private var manualDevices: List<DeviceInfo> = emptyList()
    private var peerDevices: List<DeviceInfo> = emptyList()
    private var scannedDevices: List<DeviceInfo> = emptyList()

    private var identityManager: IdentityManager? = null

    // ================================================================
    //  初始化
    // ================================================================
    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        val preferences = context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs = preferences
        nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

        manualDevices = loadManualDevices()
        _quality.value = preferences.getInt(KEY_QUALITY, 1)
        rebuild()
    }

    fun setIdentityManager(manager: IdentityManager) {
        if (identityManager === manager) return
        identityManager = manager
        viewModelScope.launch {
            manager.verifiedPeers.collect { peers ->
                peerDevices = peers.map { peer ->
                    DeviceInfo(
                        id = peer.machineCode,
                        ip = peer.ip,
                        name = peer.deviceName,
                        isManual = false,
                        note = "",
                        isOnline = peer.isOnline,
                        machineCode = peer.machineCode
                    )
                }
                rebuild()
            }
        }
        viewModelScope.launch {
            manager.peers.collect { peers ->
                // 未验证设备只作为“发现中”补充，不覆盖已验证信息
                val verifiedIds = peerDevices.map { it.id }.toSet()
                val extra = peers.filter { it.machineCode !in verifiedIds }.map { peer ->
                    DeviceInfo(
                        id = peer.machineCode,
                        ip = peer.ip,
                        name = peer.deviceName,
                        isOnline = false,
                        machineCode = peer.machineCode
                    )
                }
                scannedDevices = (scannedDevices + extra).distinctBy { it.id }
                rebuild()
            }
        }
    }

    private fun rebuild() {
        val merged = LinkedHashMap<String, DeviceInfo>()
        peerDevices.forEach { merged[it.id] = it }
        scannedDevices.forEach { scanned ->
            val existing = merged[scanned.id]
            if (existing == null) {
                merged[scanned.id] = scanned
            } else if (!existing.isOnline && scanned.isOnline) {
                merged[scanned.id] = existing.copy(isOnline = true, ip = scanned.ip)
            }
        }
        manualDevices.forEach { manual ->
            val existing = merged[manual.id]
            merged[manual.id] = if (existing == null) {
                manual
            } else {
                manual.copy(
                    isOnline = existing.isOnline,
                    ip = existing.ip,
                    name = if (existing.name.isNotBlank()) existing.name else manual.name,
                    machineCode = existing.machineCode.ifEmpty { manual.machineCode }
                )
            }
        }
        _devices.value = merged.values.toList()
        // 保持选中项与最新数据同步
        val selected = _selectedDevice.value
        if (selected != null) {
            _selectedDevice.value = merged[selected.id]
        }
    }

    // ================================================================
    //  手动设备持久化
    // ================================================================
    private fun loadManualDevices(): List<DeviceInfo> {
        val preferences = prefs ?: return emptyList()
        return try {
            val raw = preferences.getString(KEY_MANUAL, null) ?: return emptyList()
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val ip = obj.optString("ip")
                    if (ip.isEmpty()) continue
                    add(
                        DeviceInfo(
                            id = obj.optString("id", "manual|$ip"),
                            ip = ip,
                            name = obj.optString("name", "手动连接"),
                            isManual = true,
                            note = obj.optString("note"),
                            isOnline = false,
                            machineCode = obj.optString("machineCode")
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "读取手动设备失败", e)
            emptyList()
        }
    }

    private fun saveManualDevices() {
        val preferences = prefs ?: return
        try {
            val array = JSONArray()
            manualDevices.forEach { device ->
                array.put(
                    JSONObject()
                        .put("id", device.id)
                        .put("ip", device.ip)
                        .put("name", device.name)
                        .put("note", device.note)
                        .put("machineCode", device.machineCode)
                )
            }
            preferences.edit().putString(KEY_MANUAL, array.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "保存手动设备失败", e)
        }
    }

    // ================================================================
    //  Debug
    // ================================================================
    fun toggleDebugMode() {
        _isDebugMode.value = !_isDebugMode.value
        _debugInfo.value = if (_isDebugMode.value) buildDebugInfo() else ""
        _statusMessage.value = if (_isDebugMode.value) "Debug 模式已开启" else "Debug 模式已关闭"
    }

    private fun buildDebugInfo(): String = buildString {
        appendLine("调试信息")
        appendLine("扫描状态: ${if (_isScanning.value) "运行中" else "空闲"}")
        appendLine("扫描进度: ${_scanProgress.value}")
        appendLine("设备数量: ${_devices.value.size}（在线 ${_devices.value.count { it.isOnline }}）")
        appendLine("已信任: ${peerDevices.size}，扫描: ${scannedDevices.size}，手动: ${manualDevices.size}")
        appendLine("本机: ${identityManager?.machineCode ?: "-"}")
        appendLine("网段: ${localSubnetBase()}.x")
        appendLine("端口: udp ${Protocol.UDP_PORT} / tcp ${Protocol.TCP_PORT} / 画面 ${Protocol.STREAM_PORT}")
        appendLine("画质: ${qualityLabel(_quality.value)}")
        appendLine("选中: ${_selectedDevice.value?.ip ?: "无"}")
        appendLine("----")
        appendLine(CommandExecutor.getStatus())
    }

    private fun qualityLabel(level: Int): String = when (level) {
        0 -> "流畅 720p"
        1 -> "标准 1080p"
        else -> "高清 原始"
    }

    // ================================================================
    //  画质 / 指令
    // ================================================================
    fun setQuality(level: Int) {
        _quality.value = level
        prefs?.edit()?.putInt(KEY_QUALITY, level)?.apply()
        viewModelScope.launch(Dispatchers.IO) {
            val device = _selectedDevice.value ?: return@launch
            val code = device.machineCode.ifEmpty { identityManager?.machineCode.orEmpty() }
            val sent = sendLine(
                device.ip,
                Protocol.QUALITY_PORT,
                "RES|$code|$level",
                2000
            )
            if (sent != null) {
                _statusMessage.value = "画质已切换: ${qualityLabel(level)}"
            } else {
                _statusMessage.value = "画质切换失败（设备未连接画面服务）"
            }
        }
    }

    fun sendCommand(command: String) {
        val device = _selectedDevice.value
        if (device == null) {
            _statusMessage.value = "请先选择设备"
            return
        }
        if (!device.isOnline) {
            _statusMessage.value = "设备离线，无法发送指令"
            return
        }
        val androidCode = identityManager?.machineCode.orEmpty()
        val targetCode = device.machineCode
        if (targetCode.isEmpty()) {
            _statusMessage.value = "该设备尚未完成身份握手，请先刷新设备"
            return
        }
        _statusMessage.value = "正在发送: $command"

        viewModelScope.launch(Dispatchers.IO) {
            val reply = sendLine(
                device.ip,
                Protocol.TCP_PORT,
                "CMD|$androidCode|$command",
                4000
            )
            withContext(Dispatchers.Main) {
                _statusMessage.value = when {
                    reply == null -> "指令发送失败：无响应"
                    reply.startsWith("RESULT|") -> {
                        val parts = reply.split('|')
                        val ok = parts.getOrNull(1) == "ok"
                        val message = parts.drop(2).joinToString("|").ifEmpty { reply }
                        if (ok) "$command → $message" else "执行失败: $message"
                    }
                    reply.startsWith("REJECT") -> "设备拒绝执行: $reply"
                    else -> "$command → $reply"
                }
            }
        }
    }

    /** 建立短连接写一行，读取一行响应。 */
    private fun sendLine(ip: String, port: Int, line: String, timeoutMs: Int): String? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.tcpNoDelay = true
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                writer.write(line)
                writer.write("\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                reader.readLine()?.trim()
            }
        } catch (e: Exception) {
            Log.w(TAG, "请求 $ip:$port 失败: ${e.message}")
            null
        }
    }

    // ================================================================
    //  扫描
    // ================================================================
    fun startHybridDiscovery() {
        if (_isScanning.value) {
            stopScan()
            return
        }
        _isScanning.value = true
        _statusMessage.value = "正在扫描局域网..."
        _scanProgress.value = "0/254"
        identityManager?.announce()

        scanJob = viewModelScope.launch {
            val base = withContext(Dispatchers.IO) { localSubnetBase() }
            val targets = (1..254).map { "$base.$it" }
            var done = 0
            val found = mutableListOf<DeviceInfo>()

            coroutineScope {
                val semaphore = Semaphore(SCAN_CONCURRENCY)
                targets.map { ip ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val device = probe(ip)
                            synchronized(found) {
                                if (device != null) found.add(device)
                                done++
                                _scanProgress.value = "$done/254"
                            }
                            device
                        }
                    }
                }.awaitAll()
            }

            scannedDevices = (scannedDevices + found).distinctBy { it.id }
            rebuild()
            _isScanning.value = false
            _scanProgress.value = "254/254"
            _statusMessage.value = if (found.isEmpty()) {
                "未发现设备，请确认 PC Agent 已启动且在同一网段"
            } else {
                "发现 ${found.size} 台设备"
            }
        }
    }

    fun deepScan() {
        // 与普通扫描共用同一套 TCP 探测逻辑，额外做一次 ARP 表解析（更省时）
        if (_isScanning.value) {
            _statusMessage.value = "扫描进行中..."
            return
        }
        _isScanning.value = true
        _statusMessage.value = "深度扫描中..."
        _scanProgress.value = "0/254"
        scanJob = viewModelScope.launch {
            val candidates = withContext(Dispatchers.IO) { arpHosts() }.ifEmpty {
                val base = withContext(Dispatchers.IO) { localSubnetBase() }
                (1..254).map { "$base.$it" }
            }
            var done = 0
            val found = mutableListOf<DeviceInfo>()
            coroutineScope {
                val semaphore = Semaphore(SCAN_CONCURRENCY)
                candidates.map { ip ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val device = probe(ip)
                            synchronized(found) { if (device != null) found.add(device) }
                            done++
                            _scanProgress.value = "$done/${candidates.size}"
                            device
                        }
                    }
                }.awaitAll()
            }
            scannedDevices = (scannedDevices + found).distinctBy { it.id }
            rebuild()
            _isScanning.value = false
            _scanProgress.value = "${candidates.size}/${candidates.size}"
            _statusMessage.value = if (found.isEmpty()) "深度扫描未发现设备" else "发现 ${found.size} 台设备"
        }
    }

    fun shizukuScan() {
        if (_isScanning.value) {
            stopScan()
            return
        }
        if (!ShizukuManager.canUseHighPrivilege() && !DhizukuManager.isPermissionGranted()) {
            _statusMessage.value = "需要 Shizuku 或 Dhizuku 权限"
            return
        }
        _isScanning.value = true
        _statusMessage.value = "高权限扫描中..."
        _scanProgress.value = "读取 ARP 表"
        scanJob = viewModelScope.launch {
            val hosts = withContext(Dispatchers.IO) { arpHosts() }
            if (hosts.isEmpty()) {
                _isScanning.value = false
                _statusMessage.value = "ARP 表为空，请改用普通扫描"
                return@launch
            }
            val found = mutableListOf<DeviceInfo>()
            var done = 0
            coroutineScope {
                hosts.map { ip ->
                    async(Dispatchers.IO) {
                        val device = probe(ip)
                        synchronized(found) {
                            if (device != null) found.add(device)
                            done++
                            _scanProgress.value = "$done/${hosts.size}"
                        }
                    }
                }.awaitAll()
            }
            scannedDevices = (scannedDevices + found).distinctBy { it.id }
            rebuild()
            _isScanning.value = false
            _statusMessage.value = if (found.isEmpty()) "未发现设备" else "发现 ${found.size} 台设备"
        }
    }

    /** 通过 TCP PING 探测单个主机。 */
    private fun probe(ip: String): DeviceInfo? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, Protocol.TCP_PORT), SCAN_TIMEOUT_MS)
                socket.soTimeout = 1000
                socket.tcpNoDelay = true
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                writer.write("PING\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val line = reader.readLine()?.trim() ?: return null
                if (!line.startsWith("PONG")) return null
                val parts = line.split('|')
                val name = parts.getOrNull(1)?.ifBlank { null } ?: "PC"
                val code = parts.getOrNull(3)?.trim().orEmpty()
                DeviceInfo(
                    id = code.ifEmpty { ip },
                    ip = ip,
                    name = name,
                    isOnline = true,
                    machineCode = code
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 读取 ARP/邻居表，返回局域网内存活过的 IPv4 地址。 */
    private fun arpHosts(): List<String> {
        val result = mutableSetOf<String>()
        val commands = listOf("ip neigh 2>/dev/null", "cat /proc/net/arp 2>/dev/null")
        commands.forEach { cmd ->
            val output = CommandExecutor.executeCommand(cmd)
            output.lineSequence().forEach { line ->
                val ip = line.trim().split(Regex("\\s+")).firstOrNull() ?: return@forEach
                if (Protocol.isPrivateIpv4(ip)) result.add(ip)
            }
            if (result.isNotEmpty()) return@forEach
        }
        return result.toList()
    }

    private fun localSubnetBase(): String {
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (Protocol.isPrivateIpv4(host)) return host.substringBeforeLast(".")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "获取本机网段失败: ${e.message}")
        }
        return "192.168.1"
    }

    fun stopScan() {
        _isScanning.value = false
        scanJob?.cancel()
        scanJob = null
        _statusMessage.value = "扫描已停止"
    }

    // ================================================================
    //  设备管理
    // ================================================================
    fun selectDevice(device: DeviceInfo?) {
        _selectedDevice.value = device
        if (device != null) _statusMessage.value = "已选择: ${device.getDisplayName()} (${device.ip})"
    }

    fun addManualDevice(ip: String) {
        val address = ip.trim()
        if (!isValidIpv4(address)) {
            _statusMessage.value = "IP 格式不正确: $address"
            return
        }
        if (manualDevices.any { it.ip == address } || peerDevices.any { it.ip == address }) {
            _statusMessage.value = "设备已存在: $address"
            return
        }
        val device = DeviceInfo(
            id = "manual|$address",
            ip = address,
            name = "手动连接",
            isManual = true,
            isOnline = false
        )
        manualDevices = manualDevices + device
        saveManualDevices()
        rebuild()
        _selectedDevice.value = device
        _statusMessage.value = "已添加设备: $address，正在探测..."

        viewModelScope.launch(Dispatchers.IO) {
            val probed = probe(address)
            withContext(Dispatchers.Main) {
                if (probed != null) {
                    manualDevices = manualDevices.map {
                        if (it.ip == address) {
                            it.copy(
                                name = probed.name,
                                isOnline = true,
                                machineCode = probed.machineCode
                            )
                        } else it
                    }
                    saveManualDevices()
                    rebuild()
                    _statusMessage.value = "已连接: ${probed.name} ($address)"
                } else {
                    _statusMessage.value = "探测失败，请检查 PC Agent 是否运行"
                }
            }
        }
    }

    fun deleteDevice(device: DeviceInfo) {
        if (device.isManual) {
            manualDevices = manualDevices.filterNot { it.id == device.id }
            saveManualDevices()
        } else {
            identityManager?.forget(device.machineCode)
            scannedDevices = scannedDevices.filterNot { it.id == device.id }
        }
        if (_selectedDevice.value?.id == device.id) _selectedDevice.value = null
        rebuild()
        _statusMessage.value = "已删除: ${device.ip}"
    }

    fun editDeviceIp(old: DeviceInfo, newIp: String) {
        val address = newIp.trim()
        if (!isValidIpv4(address)) {
            _statusMessage.value = "IP 格式不正确"
            return
        }
        if (address == old.ip) return
        if (_devices.value.any { it.ip == address && it.id != old.id }) {
            _statusMessage.value = "该 IP 已被其他设备占用"
            return
        }
        manualDevices = manualDevices.map {
            if (it.id == old.id) it.copy(ip = address, id = "manual|$address") else it
        }
        scannedDevices = scannedDevices.map {
            if (it.id == old.id) it.copy(ip = address) else it
        }
        saveManualDevices()
        rebuild()
        _statusMessage.value = "已更新 IP: ${old.ip} → $address"
    }

    fun updateDeviceNote(device: DeviceInfo, note: String) {
        val trimmed = note.trim()
        manualDevices = if (manualDevices.any { it.id == device.id }) {
            manualDevices.map { if (it.id == device.id) it.copy(note = trimmed) else it }
        } else {
            manualDevices + DeviceInfo(
                id = device.id,
                ip = device.ip,
                name = device.name,
                isManual = true,
                note = trimmed,
                isOnline = device.isOnline,
                machineCode = device.machineCode
            )
        }
        saveManualDevices()
        rebuild()
        _statusMessage.value = if (trimmed.isEmpty()) "已清除备注" else "已更新备注: $trimmed"
    }

    // ================================================================
    //  mDNS（可选，PC Agent 未广播时不报错）
    // ================================================================
    fun startMdnsDiscovery() {
        val manager = nsdManager ?: return
        viewModelScope.launch(Dispatchers.IO) {
            var listener: NsdManager.DiscoveryListener? = null
            try {
                listener = object : NsdManager.DiscoveryListener {
                    override fun onServiceFound(info: NsdServiceInfo) {
                        val host = info.host?.hostAddress ?: return
                        val code = info.attributes?.get("mc")?.let { String(it, Charsets.UTF_8) }.orEmpty()
                        val device = DeviceInfo(
                            id = code.ifEmpty { host },
                            ip = host,
                            name = info.serviceName,
                            isOnline = true,
                            machineCode = code
                        )
                        scannedDevices = (scannedDevices + device).distinctBy { it.id }
                        rebuild()
                    }

                    override fun onServiceLost(info: NsdServiceInfo) = Unit
                    override fun onDiscoveryStarted(serviceType: String) = Unit
                    override fun onDiscoveryStopped(serviceType: String) = Unit
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                }
                manager.discoverServices("_tether._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
                withTimeoutOrNull(6000) { delay(6000) }
            } catch (e: Exception) {
                Log.w(TAG, "mDNS 发现失败: ${e.message}")
            } finally {
                try {
                    listener?.let { manager.stopServiceDiscovery(it) }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { p ->
            val n = p.toIntOrNull() ?: return false
            n in 0..255 && (p == "0" || !p.startsWith("0"))
        }
    }

    override fun onCleared() {
        super.onCleared()
        scanJob?.cancel()
    }
}