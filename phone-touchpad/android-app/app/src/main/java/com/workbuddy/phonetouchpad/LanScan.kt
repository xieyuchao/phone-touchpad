package com.workbuddy.phonetouchpad

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 局域网扫描: 找出当前网络里运行 server.py 的电脑。
 *
 * 策略: 枚举手机所有"可能连电脑"的 IPv4 接口 → 对每个 /24 子网 1..254 并发探测端口 + HTTP /status。
 *  - WiFi 局域网 (192.168.x.x) / USB 网络共享 (192.42.142.x 等) 都能扫到
 *  - 跳过蜂窝数据 (rmnet/ccmni)、VPN (tun/ppp)、P2P 等接口, 避免白扫 10.x 大网段
 *  - 纯 java.net 无第三方依赖; NetActivity 手动「自动扫描」与 NetLink 换环境自动重连共用
 */
object LanScan {
    private const val PROBE_TIMEOUT_MS = 250
    private const val THREADS = 32
    private const val SCAN_TIMEOUT_MS = 9000L

    private val SKIP_PREFIXES = listOf("rmnet", "ccmni", "tun", "ppp", "dummy", "p2p", "sit", "ip6tnl", "lo")

    /** 手机当前可能连电脑的 IPv4 /24 网段前缀 (如 "192.168.0") */
    fun subnets(): List<String> {
        val result = LinkedHashSet<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                if (SKIP_PREFIXES.any { name.startsWith(it) }) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val parts = host.split(".")
                        if (parts.size == 4) result.add("${parts[0]}.${parts[1]}.${parts[2]}")
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }

    /** 探测某 IP 的 port 是否运行本项目 server.py (端口开放且 /status 返回我们的应答) */
    fun probe(ip: String, port: Int, timeoutMs: Int = PROBE_TIMEOUT_MS): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                s.soTimeout = timeoutMs
                val out = s.getOutputStream()
                out.write("GET /status HTTP/1.1\r\nHost: $ip\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val buf = ByteArray(512)
                val n = s.getInputStream().read(buf)
                if (n <= 0) {
                    false
                } else {
                    val text = String(buf, 0, n, Charsets.ISO_8859_1)
                    text.contains("PhoneTouchpad") || text.contains("\"pin_required\"")
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 并发扫描所有子网, 找到第一台运行 server.py 的电脑立即返回; 找不到返回 null (最多约 9 秒) */
    fun find(port: Int, timeoutMs: Int = PROBE_TIMEOUT_MS): String? {
        val subs = subnets()
        if (subs.isEmpty()) return null
        val total = subs.size * 254
        val pool = Executors.newFixedThreadPool(THREADS) { r ->
            Thread(r, "lanscan").apply { isDaemon = true }
        }
        val found = AtomicReference<String?>(null)
        val latch = CountDownLatch(total)
        try {
            for (sub in subs) {
                for (i in 1..254) {
                    val ip = "$sub.$i"
                    try {
                        pool.execute {
                            try {
                                if (found.get() == null && probe(ip, port, timeoutMs)) {
                                    found.compareAndSet(null, ip)
                                }
                            } finally {
                                latch.countDown()
                            }
                        }
                    } catch (_: Exception) {
                        latch.countDown()
                    }
                }
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SCAN_TIMEOUT_MS)
            while (found.get() == null) {
                val left = deadline - System.nanoTime()
                if (left <= 0) break
                if (latch.await(80, TimeUnit.MILLISECONDS)) break
            }
        } catch (_: InterruptedException) {
        } finally {
            pool.shutdownNow()
        }
        return found.get()
    }
}
