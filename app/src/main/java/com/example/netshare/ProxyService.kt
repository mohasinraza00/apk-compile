package com.example.netshare

import android.app.*
import android.content.Intent
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.*
import java.io.*
import java.net.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class ProxyService : Service() {
    companion object {
        const val PORT = 8282
        @Volatile var state = "বন্ধ আছে"
        val usage = ConcurrentHashMap<String, AtomicLong>()
        fun report() = state + usage.entries.joinToString("") {
            "\n${it.key}: %.2f MB".format(it.value.get() / 1048576.0)
        }
    }

    private lateinit var p2p: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private var started = false
    private var limit = 0L
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private var wake: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        p2p = getSystemService(WifiP2pManager::class.java)
        channel = p2p.initialize(this, mainLooper, null)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("s", "Sharing", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "s").setContentTitle("নেট শেয়ার চালু")
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build())
        if (started) return START_STICKY
        started = true
        usage.clear()
        wifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "netshare:wifi")
            .apply { acquire() }
        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "netshare:proxy").apply { acquire() }
        val c = getSharedPreferences("cfg", MODE_PRIVATE)
        limit = (c.getString("limit", "0")?.toLongOrNull() ?: 0L) * 1048576
        val config = WifiP2pConfig.Builder()
            .setNetworkName("DIRECT-NS-" + c.getString("name", "MyShare"))
            .setPassphrase(c.getString("pass", "12345678")!!)
            .setGroupOperatingBand(if (c.getBoolean("band5", false))
                WifiP2pConfig.GROUP_OWNER_BAND_5GHZ else WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            .build()
        state = "চালু হচ্ছে..."
        val create = Runnable {
          try {
            p2p.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { handler.postDelayed({ serve(c.getString("name", "")!!, c.getString("pass", "")!!) }, 2000) }
                override fun onFailure(r: Int) {
                    state = "হটস্পট চালু হয়নি (কোড $r)। Wi-Fi ও Location অন করুন, অথবা অন্য ব্যান্ড দিন।"
                    stopSelf()
                }
            })
          } catch (e: Exception) { state = "সমস্যা: ${e.message}"; stopSelf() }
        }
        p2p.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { handler.postDelayed(create, 1000) }
            override fun onFailure(r: Int) { handler.post(create) }
        })
        return START_STICKY
    }

    private fun serve(name: String, pass: String) {
        if (!started) return
        thread {
            try {
                // শুধু হটস্পটের ঠিকানায় শোনে, বাড়ির Wi-Fi থেকে ঢোকা যাবে না
                var bound: ServerSocket? = null
                var tries = 0
                while (bound == null) {
                    try {
                        bound = ServerSocket(PORT, 50, InetAddress.getByName("192.168.49.1"))
                    } catch (e: IOException) {
                        if (++tries >= 10 || !started) throw e
                        Thread.sleep(1000)
                    }
                }
                val s: ServerSocket = bound!!
                if (!started) { s.close(); return@thread }
                server = s
                state = "চালু\nনাম: DIRECT-NS-$name\nপাসওয়ার্ড: $pass\nপ্রক্সি: 192.168.49.1\nপোর্ট: $PORT"
                while (!s.isClosed) { val client = s.accept(); sockets.add(client); pool.execute { handle(client) } }
            } catch (e: Exception) {
                if (started) { state = "প্রক্সি চালু হয়নি: ${e.message}"; stopSelf() }
            }
        }
    }

    private fun readLine(i: InputStream): String {
        val b = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) b.append(c.toChar())
            if (b.length > 16384) throw IOException("header too long")
        }
        return b.toString()
    }

    private fun open(host: String, port: Int): Socket {
        val a = InetAddress.getByName(host)
        if (a.isLoopbackAddress || a.isAnyLocalAddress) throw IOException("blocked")
        val s = Socket()
        sockets.add(s)
        try { s.connect(InetSocketAddress(a, port), 15000) }
        catch (e: IOException) { sockets.remove(s); s.close(); throw e }
        return s
    }

    private fun handle(client: Socket) {
        var remote: Socket? = null
        try {
            val used = usage.getOrPut(client.inetAddress.hostAddress!!) { AtomicLong() }
            if (limit > 0 && used.get() >= limit) return
            val input = BufferedInputStream(client.getInputStream())
            val first = readLine(input).split(" ")
            if (first.size < 3) return
            val headers = generateSequence { readLine(input).ifEmpty { null } }.toList()
            if (first[0] == "CONNECT") {
                val u = URI("https://" + first[1])
                remote = open(u.host, u.port)
                client.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            } else {
                val u = URL(first[1])
                remote = open(u.host, if (u.port > 0) u.port else 80)
                val kept = headers.filterNot { it.startsWith("Proxy-", true) || it.startsWith("Connection:", true) }
                val req = "${first[0]} ${u.file.ifEmpty { "/" }} ${first[2]}\r\n" +
                    kept.joinToString("") { "$it\r\n" } + "Connection: close\r\n\r\n"
                remote.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                used.addAndGet(req.length.toLong())
            }
            val r = remote
            pool.execute { pipe(input, r.getOutputStream(), used, client, r) }
            pipe(r.getInputStream(), client.getOutputStream(), used, client, r)
        } catch (_: Exception) {
        } finally {
            client.close(); remote?.close()
            sockets.remove(client); remote?.let { sockets.remove(it) }
        }
    }

    private fun pipe(i: InputStream, o: OutputStream, used: AtomicLong, a: Socket, b: Socket) {
        try {
            val buf = ByteArray(8192)
            while (true) {
                val n = i.read(buf)
                if (n < 0 || (limit > 0 && used.addAndGet(0) >= limit)) break
                o.write(buf, 0, n)
                used.addAndGet(n.toLong())
            }
        } catch (_: IOException) {
        } finally { a.close(); b.close() }
    }

    override fun onDestroy() {
        started = false
        handler.removeCallbacksAndMessages(null)
        server?.close()
        sockets.forEach { it.close() }
        sockets.clear()
        wifi?.let { if (it.isHeld) it.release() }
        wake?.let { if (it.isHeld) it.release() }
        pool.shutdownNow()
        p2p.removeGroup(channel, null)
        if (state.startsWith("চালু")) state = "বন্ধ আছে"
        super.onDestroy()
    }
}
