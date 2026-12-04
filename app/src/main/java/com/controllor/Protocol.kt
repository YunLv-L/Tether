package com.tether.controller

/**
 * Tether 局域网协议常量与解析工具。
 *
 * 所有报文均为 UTF-8 文本，行尾 '\n'（TCP），UDP 报文不带换行。
 *
 * UDP 5555  发现：PC -> 广播   TETHER_AGENT|name|ip|machineCode|ts
 *                  手机 -> 单播 TETHER_ACK|name|machineCode|ts
 * TCP 5556  身份：PC -> SYN|pcMachineCode|pcName
 *                  手机 -> SYN-ACK|androidMachineCode|androidName
 *                  PC -> ACK|androidMachineCode
 *                  手机 -> CONNECTED|androidName|androidMachineCode
 *                  之后双向 PING / PONG 保活
 * TCP 5556  指令：手机 -> CMD|androidMachineCode|command
 *                  PC  -> RESULT|ok|message
 * TCP 5557  画面：手机 -> HELLO|androidMachineCode
 *                  PC  -> OK|width|height  或 DENY|reason
 *                  之后 PC 持续发送 [4 字节小端长度][JPEG 数据]
 * TCP 5558  画质：手机 -> RES|androidMachineCode|level(0..2)
 *                  PC  -> OK|level
 */
object Protocol {
    const val UDP_PORT = 5555
    const val TCP_PORT = 5556
    const val STREAM_PORT = 5557
    const val QUALITY_PORT = 5558

    /** 局域网内超过该时间没有收到任何报文即判定离线。 */
    const val PEER_TIMEOUT_MS = 60_000L

    /** UDP 发现缓存有效期。 */
    const val DISCOVERY_TTL_MS = 60_000L

    const val HEARTBEAT_INTERVAL_MS = 10_000L

    const val CMD_LOCK = "lock"
    const val CMD_SLEEP = "sleep"
    const val CMD_SHUTDOWN = "shutdown"

    fun isLoopback(ip: String?): Boolean =
        ip == null || ip == "::1" || ip.startsWith("127.")

    /** 判断是否为 RFC1918 私有地址，用于过滤掉移动网络 / 虚拟网卡。 */
    fun isPrivateIpv4(host: String?): Boolean {
        if (host.isNullOrEmpty()) return false
        val parts = host.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return when (a) {
            10 -> true
            192 -> b == 168
            172 -> b in 16..31
            else -> false
        }
    }

    /** 由 IP + 掩码前缀长度推算定向广播地址，失败时退回 /24 广播。 */
    fun broadcastAddress(ip: String, prefixLength: Int = 24): String? {
        val parts = ip.split('.').map { it.toIntOrNull() ?: return null }
        if (parts.size != 4) return null
        var value = (parts[0].toLong() shl 24) or (parts[1].toLong() shl 16) or
                (parts[2].toLong() shl 8) or parts[3].toLong()
        val hostBits = 32 - prefixLength.coerceIn(8, 30)
        val mask = ((1L shl hostBits) - 1).inv() and 0xFFFFFFFFL
        value = (value and mask) or ((1L shl hostBits) - 1)
        return "${(value shr 24) and 0xFF}.${(value shr 16) and 0xFF}.${(value shr 8) and 0xFF}.${value and 0xFF}"
    }
}