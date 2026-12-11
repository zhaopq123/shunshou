package com.zpq.phoneagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 端侧执行器：一个类同时是三样东西
 *   1) AccessibilityService  —— 读节点树 / 执行动作（也是风控能看到的信号来源，已知边界）
 *   2) 前台服务              —— 常驻不被杀
 *   3) 局域网 HTTP 服务端    —— 不依赖第三方库（ServerSocket + 内置 org.json）
 *
 * 关键设计（都是实测逼出来的，见 PLAN.md）：
 *   · /ui 输出与 uiautomator **同 schema** 的 XML，这样 phone.py 上层零改动
 *   · 坐标一律是**显示像素**，与 dispatchGesture 同一坐标空间；截图帧若缩放，
 *     换算只准在 PC 侧一个函数里做（PROTOCOL.md 第 4 节）
 *   · epoch：窗口/内容变化即递增；带旧 epoch 的动作**拒绝执行**（STALE_TREE），
 *     绝不点旧坐标 —— 保证"零次静默点错"，不保证"百分百点准"
 *   · 三段式点击：performAction → 回读 → 降级 gesture → 回读 → TAP_UNCONFIRMED
 *     写动作**没有回读确认就不算成功**
 */
class AgentService : AccessibilityService() {

    companion object {
        const val PORT = 8712
        private const val CHANNEL = "agent_fg"
        @Volatile var instance: AgentService? = null
            private set

        /** 前台包名：由事件流维护，不再像 adb 路径那样每次起一条 shell 去查 */
        @Volatile var lastPkg: String = ""
        @Volatile var lastActivity: String = ""

        fun isRunning() = instance != null

        /** HTTP 是否真的在监听（端口绑定成功且 serverTag 为 true）。
         *  比 isRunning 更可靠——instance 不为 null 但 HTTP 可能还在 startHttp 的 pool.execute 里没完成，
         *  或 bind 失败让 serverTag 归位。界面状态显示要用这个。 */
        fun isListening(): Boolean {
            return try {
                val s = instance ?: return false
                // serverTag 是 startHttp() 入口的 compareAndSet 守卫，为 false 说明没进或已退出
                val field = AgentService::class.java.getDeclaredField("serverTag")
                field.isAccessible = true
                val serverTag = field.get(s) as AtomicBoolean
                if (!serverTag.get()) return false
                // server 字段：bind 成功后才赋值
                val srvField = AgentService::class.java.getDeclaredField("server")
                srvField.isAccessible = true
                val srv = srvField.get(s) as? ServerSocket
                srv?.isBound == true
            } catch (e: Exception) { false }
        }

        /** 本机 WLAN 的 IPv4。手机自己要能把地址显示出来——否则"手机 IP 是多少"就得去设置里翻。
         *  放 companion 里是因为 MainActivity 也要用（实例方法没法用类名调）。 */
        fun localIp(): String = try {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress ?: ""
        } catch (e: Exception) { "" }

        /** Build 名：/caps、/version、主界面共用同一份，避免三处各写各的。 */
        const val BUILD = "v24-selfheal"
        fun buildName() = BUILD

        /** 通过 Secure settings 直写启动无障碍服务。需要 WRITE_SECURE_SETTINGS 权限。 */
        fun start(ctx: Context) {
            try {
                val svc = "com.zpq.phoneagent/com.zpq.phoneagent.AgentService"
                val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                val list = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                if (svc !in list) list.add(svc)
                Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    list.joinToString(":"))
                Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            } catch (e: Exception) { android.util.Log.e("AgentService", "start fail", e) }
        }

        /** 通过 Secure settings 直写停止无障碍服务。 */
        fun stop(ctx: Context) {
            try {
                val svc = "com.zpq.phoneagent/com.zpq.phoneagent.AgentService"
                val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                val list = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() && it != svc }.toMutableList()
                Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    list.joinToString(":"))
                Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED,
                    if (list.isEmpty()) 0 else 1)
            } catch (e: Exception) { android.util.Log.e("AgentService", "stop fail", e) }
        }

        /** v24 自愈：等价于用户去设置里把开关"关 → 开"一次。
         *  覆盖安装后系统不会重新 bind 已有服务，服务实例继承到的 AccessibilityServiceInfo
         *  是空壳（eventTypes=0 / flags=0），表现为读屏、截图全 400 NO_ROOT，但 settings 里
         *  仍显示"已启用"——用户看到开关是开的，实际什么都没生效（实测踩过）。
         *  做法：只把自己的条目从 enabled 列表摘掉（值变化 → 系统 unbind），400ms 后写回
         *  （值再次变化 → 系统重新 bind 并重读 XML 的 eventTypes/flags）。
         *  不清空整个列表，避免顺带关掉用户别的无障碍服务。 */
        fun rebind(ctx: Context) {
            try {
                val svc = "com.zpq.phoneagent/com.zpq.phoneagent.AgentService"
                val cr = ctx.contentResolver
                val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                val without = cur.split(':').map { it.trim() }.filter { it.isNotEmpty() && it != svc }
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    without.joinToString(":"))
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    try {
                        val now = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
                        val l2 = now.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                        if (svc !in l2) l2.add(svc)
                        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            l2.joinToString(":"))
                        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                    } catch (_: Exception) {}
                }, 400)
            } catch (e: Exception) { android.util.Log.e("AgentService", "rebind fail", e) }
        }
    }

    private val serverTag = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private val pool = Executors.newSingleThreadExecutor()
    /** 自更新下载/安装专用：pool 被 accept 循环长期占用，任务丢进去永远不会执行。 */
    private val ioPool = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqId = AtomicInteger(0)
    @Volatile private var lastEventAt = 0L
    /** 4 位 token 只有 9000 种，必须限速：连续错 5 次锁 60 秒。 */
    private var authFail = 0
    @Volatile private var authLockUntil = 0L

    /** 常驻唤醒锁：只挡 CPU/网络休眠，不点屏幕（点屏另走 /wake）。
     *  之前没有它 ⇒ 手机深度休眠后 HTTP 直接失联，PC 侧表现为"mDNS 在广播但端口拒连"。 */
    private var cpuLock: android.os.PowerManager.WakeLock? = null

    // ---------------------------------------------------------------- 生命周期

    /** v24：HTTP 提前到 onCreate 启动。
     *  原因：覆盖安装后无障碍常处于"半绑定"状态（settings 里 enabled，但 onServiceConnected
     *  拿到的 AccessibilityServiceInfo 是空壳：eventTypes=0、flags=0，不派发事件、
     *  rootInActiveWindow=null、takeScreenshot 直接失败）。
     *  此时若 HTTP 只挂在 onServiceConnected 里，就永远起不来 ⇒ 连自愈端点都调不到，
     *  只能靠人去设置里手动 toggle（实测过一次：toggle 后 selftest 9/9 全绿）。
     *  放 onCreate 后：进程一启动 HTTP 就在，可用 POST /restart 自动完成 toggle 等价动作。 */
    override fun onCreate() {
        super.onCreate()
        startHttp()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            // FLAG_INCLUDE_NOT_IMPORTANT_VIEWS 必须常驻开：关掉时框架会把 App 标成"无障碍不重要"的
            // 中间容器**扁平化**掉（小米内容中心实测 87 节点 vs 开着的 209 节点），
            // 而 u2/uiautomator 的树是带容器的（144）。默认口径要等价 u2，就得开着这个 flag，
            // 再靠 UiTree 的 visible-to-user 过滤把不可见节点丢掉。见 UiTree 头部 v5 注释。
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            notificationTimeout = 80
        }
        becomeForeground()
        acquireCpuLock()
        // 主动读一次当前窗口：lastPkg 若只靠窗口变化事件维护，服务启动时屏幕静止 ⇒ 一直是空，
        // 会让 /selftest 的 foreground_known 误报（上一版实测就是这样）
        try {
            rootInActiveWindow?.packageName?.toString()?.let { if (it.isNotEmpty()) lastPkg = it }
        } catch (_: Exception) {
        }
        startHttp()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val pkg = event.packageName?.toString() ?: ""
                if (pkg.isNotEmpty() && pkg != lastPkg) {
                    lastPkg = pkg
                    lastActivity = event.className?.toString() ?: lastActivity
                }
                UiTree.bump()
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> UiTree.bump()
            else -> {}
        }
        lastEventAt = System.currentTimeMillis()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        serverTag.set(false)
        try { server?.close() } catch (_: Exception) {}
        pool.shutdownNow()
        ioPool.shutdownNow()
        try { cpuLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        cpuLock = null
        instance = null
        super.onDestroy()
    }

    private fun acquireCpuLock() {
        if (cpuLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            cpuLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "phoneagent:cpu").apply {
                setReferenceCounted(false)
            }
            cpuLock?.acquire()
            AgentLog.line(this, "cpu wakelock acquired")
        } catch (e: Exception) {
            AgentLog.line(this, "cpu wakelock failed: ${e.message}")
        }
    }

    private fun becomeForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.agent_channel),
                    NotificationManager.IMPORTANCE_LOW)
            )
        }
        val n: Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.app_name))
                .setContentText("端口 $PORT · 前台 $lastPkg")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle(getString(R.string.app_name))
                .setContentText("端口 $PORT")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .build()
        }
        try {
            // SPECIAL_USE 常量在 ServiceInfo 上（不是 Service），且只有 Android 14+ 才是有效的前台服务类型
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(1, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            // 不静默：前台服务起不来 = 一定会被 ROM 杀，这条必须让 /selftest 报出来
            fgError = e.message ?: "startForeground failed"
        }
    }

    @Volatile var fgError: String? = null

    // ---------------------------------------------------------------- HTTP

    private fun startHttp() {
        if (!serverTag.compareAndSet(false, true)) return
        pool.execute {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(PORT))
                server = s
                while (serverTag.get()) {
                    val sock = try { s.accept() } catch (e: Exception) { break }
                    try { handle(sock) } catch (_: Exception) {} finally {
                        try { sock.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                httpError = e.message ?: "server failed"
            }
        }
    }

    @Volatile var httpError: String? = null

    private fun handle(sock: Socket) {
        sock.soTimeout = 20000
        val ins: InputStream = sock.getInputStream()
        // 不能再用 BufferedReader：文件上传的 body 是原始字节，字符流的预读会把二进制吞进缓冲里。
        val head = readHead(ins) ?: return
        val parts = head.first.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val pathQ = parts[1]
        val path = pathQ.substringBefore("?")
        val query = pathQ.substringAfter("?", "")
        val headers = head.second
        val token = headers["x-agent-token"] ?: headers["authorization"]?.removePrefix("Bearer ")
        val storedToken = AgentPrefs.token(this)
        val needAuth = storedToken.isNotEmpty()
        val nowMs = System.currentTimeMillis()
        if (nowMs < authLockUntil) {
            write(sock, 429, "application/json",
                json("error" to "TOO_MANY_AUTH_FAILURES",
                     "retry_after_ms" to (authLockUntil - nowMs)).toString())
            return
        }
        if (needAuth && token != storedToken) {
            authFail++
            if (authFail >= 5) {
                authLockUntil = nowMs + 60_000
                authFail = 0
            }
            write(sock, 401, "application/json", json("error" to "BAD_TOKEN").toString())
            return
        }
        if (needAuth) authFail = 0
        // .NET / PowerShell 默认 Expect: 100-continue；不回这一行，客户端会先等 1~2 秒
        // 再自己发 body，最后把"服务端已处理"误报成连接被意外关闭（实测上传时踩到）
        if (headers["expect"]?.lowercase()?.contains("100-continue") == true) {
            val out0 = sock.getOutputStream()
            out0.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            out0.flush()
        }
        val cl = headers["content-length"]?.toLongOrNull() ?: 0L
        val t0 = System.currentTimeMillis()
        // 上传：body 是原始字节，流式落盘，不进内存
        if (method == "POST" && path == "/file") {
            val name = Caps.safeName(qParam(query, "name"))
            val resp = jsonResp(Caps.save(this, name, ins, cl))
            write(sock, 200, resp.type, resp.text)
            resp.log(reqId.incrementAndGet(), method, path, System.currentTimeMillis() - t0)
            return
        }
        val body = if (method == "POST" && cl > 0) readBody(ins, cl) else ""
        val resp = route(method, path, body, query)
        // 只有 OK 算 200；FRAME_FAILED / NO_ROOT / UNSUPPORTED 这些都必须是非 2xx，
        // 否则客户端会把错误 JSON 当图片存下来（第一版就这样把 96 字节的错误存成了 .png）
        write(sock, if (resp.code == "OK") 200 else 400, resp.type, resp.text,
              resp.bytes, resp.extra)
        resp.log(reqId.incrementAndGet(), method, path, System.currentTimeMillis() - t0)
    }

    /** 按字节读请求头。字符流会在二进制 body 之前预读，混用必丢字节；头超过 64KB 视为异常。 */
    private fun readHead(ins: InputStream): Pair<String, MutableMap<String, String>>? {
        val line = StringBuilder()
        val headers = HashMap<String, String>()
        var reqLine: String? = null
        val one = ByteArray(1)
        var bytes = 0
        while (true) {
            if (ins.read(one) < 0) return null
            bytes++
            if (bytes > 65536) return null
            val c = one[0].toInt()
            when {
                c == 13 -> {}
                c == 10 -> {
                    val s = line.toString()
                    line.setLength(0)
                    if (reqLine == null) {
                        if (s.isEmpty()) return null
                        reqLine = s
                    } else if (s.isEmpty()) {
                        return Pair(reqLine!!, headers)
                    } else {
                        val i = s.indexOf(':')
                        if (i > 0) headers[s.substring(0, i).trim().lowercase()] = s.substring(i + 1).trim()
                    }
                }
                else -> line.append(c.toChar())
            }
        }
    }

    private fun readBody(ins: InputStream, cl: Long): String {
        if (cl <= 0 || cl > 8L * 1024 * 1024) return ""
        val bytes = ByteArray(cl.toInt())
        var got = 0
        while (got < bytes.size) {
            val r = ins.read(bytes, got, bytes.size - got)
            if (r < 0) break
            got += r
        }
        return String(bytes, 0, got)
    }

    /** query 里按 key 取值并 URL 解码（中文文件名必须解码，否则落盘名会是一串 %E4…） */
    private fun qParam(q: String, key: String): String {
        for (kv in q.split("&")) {
            val i = kv.indexOf('=')
            if (i > 0 && kv.substring(0, i) == key) {
                return try {
                    java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8")
                } catch (e: Exception) {
                    kv.substring(i + 1)
                }
            }
        }
        return ""
    }

    private data class Resp(val code: String, val type: String, val text: String,
                            val note: String = "", val bytes: ByteArray? = null,
                            val extra: Map<String, String> = emptyMap())
    private fun Resp.log(id: Int, m: String, p: String, ms: Long) {
        AgentLog.line(this@AgentService, "#$id $m $p -> $code ${ms}ms $note")
    }

    private fun write(sock: Socket, status: Int, type: String, text: String,
                      bytesIn: ByteArray? = null, extra: Map<String, String> = emptyMap()) {
        val bytes = bytesIn ?: text.toByteArray()
        val out: OutputStream = sock.getOutputStream()
        val head = StringBuilder("HTTP/1.1 $status OK\r\n")
            .append("Content-Type: $type")
            .append(if (bytesIn == null) "; charset=utf-8\r\n" else "\r\n")
            .append("Content-Length: ${bytes.size}\r\n")
            .append("X-Epoch: ").append(UiTree.epoch.get()).append("\r\n")
            .append("X-Pkg: ").append(lastPkg).append("\r\n")
        for ((k, v) in extra) head.append(k).append(": ").append(v).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray())
        out.write(bytes)
        out.flush()
    }

    // ---------------------------------------------------------------- 路由

    private fun route(method: String, path: String, body: String, query: String = ""): Resp {
        return when {
            method == "GET" && path == "/agent_view" -> getAgentView(query)
            method == "GET" && path == "/ui" -> getUi(query.contains("full=1"))
            method == "GET" && path == "/frame" -> getFrame(query)
            method == "GET" && path == "/fingerprint" -> getFingerprint()
            method == "GET" && path == "/caps" -> jsonResp(json(*capsPairs()))
            method == "GET" && path == "/state" -> jsonResp(json(
                // pkg 必须是"应用窗口"的包，不是输入法/状态栏的包 —— 见 appWindow() 注释
                "pkg" to (onMain(3000) { foregroundPkg() } as? String ?: lastPkg),
                "activity" to lastActivity,
                "epoch" to UiTree.epoch.get(), "last_event_ms" to lastEventAt,
                "screen" to uiSizeJson()))
            method == "GET" && path == "/selftest" -> jsonResp(selftestJson())
            method == "GET" && path == "/wake" -> getWake(query)
            method == "POST" && path == "/act" -> postAct(body)
            method == "POST" && path == "/tap" -> postTap(body)
            method == "POST" && path == "/swipe" -> postSwipe(body)
            method == "POST" && path == "/key" -> postKey(body)
            method == "POST" && path == "/text" -> postText(body)
            method == "POST" && path == "/alias" -> postAlias(body)
            // ---- v15 能力扩展：文件 / 应用 / 入口 / 设置 / 剪贴板 ----
            // 上传走 /file POST，在 handle() 里按字节直读，不进这里（这里只收文本 body）
            method == "GET" && path == "/file" -> getFile(query)
            method == "GET" && path == "/files" -> jsonResp(json("files" to Caps.listFiles(this)))
            method == "POST" && path == "/install" ->
                jsonResp(Caps.install(this, Caps.safeName(qParam(query, "name"))))
            method == "POST" && path == "/open" -> postOpen(body)
            method == "GET" && path == "/apps" -> jsonResp(json("apps" to Caps.apps(this, qParam(query, "q"))))
            method == "GET" && path == "/settings" -> getSettings(query)
            method == "POST" && path == "/settings" -> postSettings(body)
            method == "GET" && path == "/clipboard" -> jsonResp(Caps.clipGet(this))
            method == "POST" && path == "/clipboard" -> postClipboard(body)
            method == "GET" && path == "/volume" ->
                jsonResp(Caps.volume(this, qParam(query, "stream").ifEmpty { "music" }, null, null))
            method == "POST" && path == "/volume" -> postVolume(body)
            method == "POST" && path == "/ime" -> postIme(body)
            method == "GET" && path == "/version" ->
                jsonResp(json("build" to buildName(),
                    "version_code" to try { packageManager.getPackageInfo(packageName, 0).versionCode } catch (e: Exception) { -1 },
                    "alias" to AgentPrefs.displayAlias(this),
                    "token_set" to AgentPrefs.token(this).isNotEmpty()))
            method == "POST" && path == "/self-update" -> postSelfUpdate(body)
            // v24：覆盖安装后无障碍半绑定的自愈入口（等价设置里关→开一次）
            method == "POST" && path == "/restart" -> {
                rebind(applicationContext)
                jsonResp(json("status" to "REBINDING",
                    "note" to "1.5 秒后 GET /selftest 复查；HTTP 可能短暂失联后自动恢复"))
            }
            else -> Resp("ERR", "application/json", json("error" to "NO_ROUTE", "path" to path).toString())
        }
    }

    // ---------------------------------------------------------------- 文件 / 入口 / 设置（v15）

    private fun getFile(query: String): Resp {
        val name = Caps.safeName(qParam(query, "name"))
        val f = Caps.fileOf(this, name)
            ?: return Resp(
                "NO_FILE", "application/json",
                json("error" to "NO_FILE", "name" to name).toString()
            )
        return Resp("OK", Caps.mimeOf(name), "", bytes = f.readBytes())
    }

    private fun postOpen(body: String): Resp {
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val pkg = o.optString("pkg", "").ifEmpty { null }
        val url = o.optString("url", "").ifEmpty { null }
        val action = o.optString("action", "").ifEmpty { null }
        return jsonResp(Caps.open(this, pkg, url, action))
    }

    private fun getSettings(query: String): Resp {
        val ns = qParam(query, "ns").ifEmpty { "secure" }
        val key = qParam(query, "key")
        if (key.isEmpty()) {
            return Resp("BAD_REQ", "application/json", json("error" to "NEED_KEY").toString())
        }
        return jsonResp(json("ns" to ns, "key" to key, "value" to Caps.getSetting(this, ns, key)))
    }

    private fun postSettings(body: String): Resp {
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val ns = o.optString("ns", "secure")
        val key = o.optString("key", "")
        if (key.isEmpty()) {
            return Resp("BAD_REQ", "application/json", json("error" to "NEED_KEY").toString())
        }
        val value = o.optString("value", "")
        val ok = Caps.putSetting(this, ns, key, value)
        return jsonResp(json(
            "ok" to ok,
            "ns" to ns,
            "key" to key,
            "value" to Caps.getSetting(this, ns, key),
            "hint" to if (!ok) "写不进去：这个命名空间需要 WRITE_SECURE_SETTINGS（adb 一次性 pm grant）" else ""
        ))
    }

    private fun postClipboard(body: String): Resp {
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        return jsonResp(Caps.clipSet(this, o.optString("text", "")))
    }

    private fun postVolume(body: String): Resp {
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val delta = if (o.has("delta")) o.optInt("delta") else null
        val percent = if (o.has("percent")) o.optInt("percent") else null
        return jsonResp(Caps.volume(this, o.optString("stream", "music"), delta, percent))
    }

    /** 自带输入法注入文字：ACTION_SET_TEXT 写不进的自绘输入框走这条 */
    private fun postIme(body: String): Resp {
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val key = o.optString("key", "")
        if (key.isNotEmpty()) return jsonResp(Caps.imeKey(this, key))
        val text = o.optString("text", "")
        if (text.isEmpty()) {
            return Resp("BAD_REQ", "application/json", json("error" to "NEED_TEXT").toString())
        }
        return jsonResp(Caps.imeType(this, text))
    }

    /**
     * 自更新：Agent 给个 APK URL → 手机下完 PackageInstaller 静默覆盖自己 → 自动拉起。
     *   POST /self-update  {"url": "https://host/app.apk"}
     *   同步返回 {status, msg, size}，安装在后台异步跑——手机重启后新包生效。
     *   MIUI 首次会弹"是否允许这个未知来源应用安装"，用户要点一次确认；后续覆盖更新免确认。
     */
    private fun postSelfUpdate(body: String): Resp {
        // 自更新能装任意 APK，必须是最敏感的路由：没设 token 一律拒绝，
        // 避免同网段的人把「顺手」替换成别的包。
        if (AgentPrefs.token(this).isEmpty()) {
            return Resp("NEED_TOKEN", "application/json",
                json("error" to "NEED_TOKEN",
                     "hint" to "先在手机「顺手」里生成 4 位 token，电脑端写入 ~/.phone/agent_token 后再自更新").toString())
        }
        val o = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
        val url = o.optString("url", "").trim()
        if (url.isEmpty()) {
            // 也允许直接把 URL 当纯文本 body 传
            val plain = body.trim()
            if (plain.startsWith("http")) return doSelfUpdate(plain)
            return Resp("BAD_REQ", "application/json",
                json("error" to "NEED_URL", "hint" to "POST /self-update {\"url\": \"https://.../app.apk\"}").toString())
        }
        return doSelfUpdate(url)
    }

    private fun doSelfUpdate(url: String): Resp {
        val scheme = try { java.net.URI(url).scheme?.lowercase() } catch (e: Exception) { null }
        if (scheme != "http" && scheme != "https") {
            return Resp("BAD_URL", "application/json",
                json("error" to "BAD_URL", "hint" to "只接受 http/https 的 APK 地址").toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()) {
            return Resp("INSTALL_NOT_ALLOWED", "application/json",
                json("error" to "INSTALL_NOT_ALLOWED",
                     "hint" to "到「权限」页开启「安装未知应用」后再试").toString())
        }
        return try {
            val tmp = java.io.File(cacheDir, "update_${System.currentTimeMillis()}.apk")
            // 异步下载 + 装：必须用 ioPool，pool 被 HTTP accept 循环长期占用
            ioPool.execute {
                try {
                    android.util.Log.i("AgentService", "self-update: downloading $url")
                    val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "GET"; conn.connectTimeout = 15000; conn.readTimeout = 60000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "phoneagent-selfupdate/1")
                    conn.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 65536) } }
                    val size = tmp.length()
                    android.util.Log.i("AgentService", "self-update: downloaded ${size}B")
                    if (size < 1024) throw java.io.IOException("下载文件只有 ${size}B，不是有效 APK")
                    doInstallSilent(tmp)
                } catch (e: Exception) {
                    android.util.Log.e("AgentService", "self-update failed", e)
                    tmp.delete()
                }
            }
            jsonResp(json("status" to "DOWNLOADING", "url" to url))
        } catch (e: Exception) {
            jsonResp(json("status" to "FAIL", "error" to e.message))
        }
    }

    /** PackageInstaller 静默安装（覆盖当前包）。 */
    private fun doInstallSilent(apk: java.io.File) {
        val installer = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(packageName)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // 覆盖自己属于可信更新，尽量不弹「是否更新」；MIUI 首次仍会要求允许未知来源
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("apk", 0, apk.length()).use { pipe ->
                apk.inputStream().use { it.copyTo(pipe, 65536) }
                session.fsync(pipe)
            }
            val intent = Intent("com.zpq.phoneagent.INSTALL_ACTION").apply {
                setPackage(packageName)
            }
            val pi = android.app.PendingIntent.getBroadcast(this, 0, intent,
                android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(pi.intentSender)
        } finally {
            try { session.close() } catch (_: Exception) {}
            apk.delete()
        }
    }

    /**
     * 读屏。内容口径（2026-11-02 v5 用三方实测重新定的，上一版的口径是错的）：
     *   默认 = flag 开（含非重要容器）+ **丢掉 visible-to-user=false** ⇒ 等价 u2/`ph xml` 的树。
     *     实测小米内容中心页：agent 144 节点 / u2 144 节点，逐节点只差新闻滚动的 2 条时效文本。
     *   ?full=1 = 在上面基础上**再保留不可见节点**（离屏列表项、隐藏容器），实测 209 节点。
     *     给剪映/抖音那类自绘界面兜底；尾注 `toggled=N` 自证 flag 状态，N=0 说明这台 ROM
     *     忽略了 FLAG_INCLUDE_NOT_IMPORTANT_VIEWS（此时默认树会是"扁平化"的 87 节点，
     *     必须在 COMPATIBILITY.md 记为该机能力缺失，不能假装拿到了 u2 等价树）。
     * 为什么默认要过滤不可见：16 个待迁移业务脚本全按 u2 那棵树调过，`ph tap <序号>` 的序号语义
     * 必须一致；多吐 65 个不可见节点会让序号整体错位。
     */
    private fun getUi(full: Boolean): Resp {
        val xml = onMain(12000) {
            // flag 常驻开、用完**不**恢复（v5）：见 onServiceConnected 里的注释
            val toggled = setImportantFlag(true) || flagOn()
            val forest = forestOnMain()
            if (forest.isEmpty()) return@onMain null
            val body = UiTree.toXml(forest, includeInvisible = full) ?: return@onMain null
            if (full) body + "<!-- full=1 toggled=" + (if (toggled) 1 else 0) + " -->" else body
        }
        if (xml !is String) return Resp(
            "NO_ROOT", "application/json",
            json("error" to "NO_ROOT",
                 "hint" to "无障碍没真正生效（覆盖安装后常见：settings 显示已启用但 info 是空壳）。" +
                         "先 POST /restart 自愈，1.5 秒后重试；仍失败说明当前是安全窗口或系统设置里服务被关",
                 "fix" to "POST /restart",
                 "event_types" to (serviceInfo?.eventTypes ?: -1)).toString())
        return Resp("OK", "text/xml", xml)
    }

    // ---------------------------------------------------------------- 视觉与指纹（M2）

    /**
     * 截图走无障碍服务自带的 `takeScreenshot`（API 30+），**不需要 MediaProjection**，
     * 也就不需要每次弹"开始录制/共享屏幕"的同意框，更不需要 adb。
     * M2 原计划写的是 MediaProjection，那条路每次会话都要人点一次同意，成本高得多。
     */
    private fun getFrame(query: String): Resp {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Resp("UNSUPPORTED", "application/json",
                json("error" to "UNSUPPORTED", "api" to Build.VERSION.SDK_INT,
                     "hint" to "takeScreenshot 需要 API 30+；低版本继续用 adb screencap").toString())
        }
        val scale = Regex("(?:^|&)scale=([0-9.]+)").find(query)?.groupValues?.get(1)
            ?.toFloatOrNull()?.coerceIn(0.2f, 1f) ?: 1f
        val latch = java.util.concurrent.CountDownLatch(1)
        var png: ByteArray? = null
        var err = ""
        var iw = 0
        var ih = 0
        val t0 = System.currentTimeMillis()
        try {
            takeScreenshot(android.view.Display.DEFAULT_DISPLAY, mainExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        try {
                            val hb = result.hardwareBuffer
                            val hard = android.graphics.Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            val soft = hard?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            hb.close()
                            if (soft != null) {
                                val out = if (scale < 0.999f)
                                    android.graphics.Bitmap.createScaledBitmap(
                                        soft, (soft.width * scale).toInt().coerceAtLeast(1),
                                        (soft.height * scale).toInt().coerceAtLeast(1), true)
                                else soft
                                iw = out.width
                                ih = out.height
                                val bos = java.io.ByteArrayOutputStream(256 * 1024)
                                out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
                                png = bos.toByteArray()
                            }
                        } catch (e: Exception) {
                            err = "${e.javaClass.simpleName}: ${e.message}"
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        err = "ERR_$errorCode"
                        latch.countDown()
                    }
                })
        } catch (e: Exception) {
            return Resp("FRAME_FAILED", "application/json",
                json("error" to "FRAME_FAILED", "detail" to (e.message ?: "")).toString())
        }
        if (!latch.await(8, java.util.concurrent.TimeUnit.SECONDS)) err = "TIMEOUT"
        val bytes = png
        if (bytes == null) {
            return Resp("FRAME_FAILED", "application/json",
                json("error" to "FRAME_FAILED", "detail" to err,
                     "hint" to "FLAG_SECURE 页面（支付/密码）会被系统拒绝；这是能力边界，不是 bug").toString())
        }
        val (uw, uh) = uiSize()
        return Resp("OK", "image/png", "",
            note = "${bytes.size}B ${iw}x$ih scale=$scale ${System.currentTimeMillis() - t0}ms",
            bytes = bytes,
            extra = mapOf("X-Ui-W" to "$uw", "X-Ui-H" to "$uh",
                          "X-Img-W" to "$iw", "X-Img-H" to "$ih", "X-Scale" to "$scale"))
    }

    /**
     * 页面指纹：把可见树的 (class|id|text|desc|bounds) 串起来取 MD5。
     * 用途：`wait` 不必每 0.5s 拉一整棵树，比 32 字节就知道页面变没变。
     * 口径必须与 `/ui` 完全一致（同一套可见性过滤），否则"页面变了"和"树变了"对不上。
     */
    private fun getFingerprint(): Resp {
        val r = onMain(8000) {
            val forest = forestOnMain()
            if (forest.isEmpty()) return@onMain null
            val sb = StringBuilder()
            var n = 0
            for (w in forest) {
                for (node in UiTree.sequence(listOf(w))) {
                    n++
                    sb.append(node.className).append('|')
                        .append(node.viewIdResourceName ?: "").append('|')
                        .append(node.text ?: "").append('|')
                        .append(node.contentDescription ?: "").append('|')
                    val rc = Rect()
                    node.getBoundsInScreen(rc)
                    sb.append(rc.left).append(',').append(rc.top).append(',')
                        .append(rc.right).append(',').append(rc.bottom).append('\n')
                }
            }
            if (n == 0) null else arrayOf(md5(sb.toString()), n.toString(), foregroundPkg())
        }
        if (r !is Array<*>) return Resp("NO_ROOT", "application/json",
            json("error" to "NO_ROOT", "hint" to "读不到窗口树").toString())
        return jsonResp(json("fp" to r[0], "nodes" to (r[1] as String).toInt(),
                             "pkg" to r[2], "epoch" to UiTree.epoch.get()))
    }

    private fun md5(s: String): String {
        val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray())
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /** 把 FLAG_INCLUDE_NOT_IMPORTANT_VIEWS 置为 on（v5 起只用于「确保开着」，不再有临时关掉的用法）。
     *  返回是否真的改动过（ROM 可能忽略，改完要看 flagOn() 回读）。 */
    private fun setImportantFlag(on: Boolean): Boolean {
        return try {
            val si = serviceInfo ?: return false
            val mask = android.accessibilityservice.AccessibilityServiceInfo
                .FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            val want = if (on) si.flags or mask else si.flags and mask.inv()
            if (si.flags == want) return false
            si.flags = want
            serviceInfo = si
            importantErr = ""
            true
        } catch (e: Exception) {
            importantErr = "${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    @Volatile var importantErr = ""

    /**
     * 当前所有可读窗口（状态栏 / 导航条 / 别的包的授权弹窗 / 输入法都在别的窗口里）。
     * 顺序按 windows 原样，与 uiautomator dump 的窗口顺序一致（实测：活动窗→导航条→状态栏）。
     * 上一版只取 rootInActiveWindow，被 ui_diff.py 测出稳定漏读 6 个状态栏节点——见 UiTree 头部注释。
     */
    private fun forestOnMain(): List<UiTree.WinRoot> {
        val out = ArrayList<UiTree.WinRoot>()
        val seen = HashSet<Int>()
        try {
            for (w in windows) {
                if (w == null) continue
                val root = try { w.root } catch (e: Exception) { null } ?: continue
                val id = try { w.id } catch (e: Exception) { out.size }
                if (!seen.add(id)) continue
                val did = try { if (android.os.Build.VERSION.SDK_INT >= 28) w.displayId else 0 } catch (e: Throwable) { 0 }
                out.add(UiTree.WinRoot(root, did))
            }
        } catch (e: Exception) { /* ROM 不给枚举窗口时退回单窗 */ }
        if (out.isEmpty()) rootInActiveWindow?.let { out.add(UiTree.WinRoot(it)) }
        return out
    }

    private fun currentForest(): List<UiTree.WinRoot> {
        val r = onMain { forestOnMain() }
        @Suppress("UNCHECKED_CAST")
        return (r as? List<UiTree.WinRoot>) ?: emptyList()
    }

    /** currentRoot 为 null 有两种完全不同的原因，不能都当"页面没内容"：见 PROTOCOL 错误码表 */
    private fun currentRoot(): AccessibilityNodeInfo? {
        return try {
            val r = rootInActiveWindow
            if (r == null) {
                secureSuspect = true
                null
            } else { secureSuspect = false; r }
        } catch (e: Exception) {
            null
        }
    }

    @Volatile var secureSuspect = false

    /**
     * 真正的"前台 App 窗口"。
     *
     * 为什么不能只看事件流里的 lastPkg：输入法弹出来时会发 TYPE_WINDOW_STATE_CHANGED，
     * 包名是 `com.baidu.input_mi` 这类 IME，于是 lastPkg 被写成输入法 ——
     * 实测 `ph --transport agent ui --summary` 打印"前台=com.baidu.input_mi"，
     * 而真实焦点是 `com.android.settings`。`expect-pkg` 这类断言会因此全错。
     * 正解：从 windows 里挑 type=APPLICATION 且 isActive 的那扇窗（IME 的 type 是 INPUT_METHOD）。
     */
    private fun appWindow(): android.view.accessibility.AccessibilityWindowInfo? = try {
        val ws = windows
        (ws.firstOrNull {
            it != null && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive
        } ?: ws.firstOrNull {
            it != null && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
        })
    } catch (e: Exception) { null }

    /** 前台包名（必须在主线程调）。取不到应用窗口时退回事件流维护的 lastPkg。 */
    private fun foregroundPkg(): String = try {
        appWindow()?.root?.packageName?.toString()?.takeIf { it.isNotEmpty() } ?: lastPkg
    } catch (e: Exception) { lastPkg }

    private fun onMain(timeoutMs: Long = 8000, block: () -> Any?): Any? {
        // 无障碍 API 必须在主线程调；HTTP 线程在别处，所以统一走这个包装
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var res: Any? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try { res = block() } catch (e: Exception) { res = e } finally { latch.countDown() }
        }
        if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return "TIMEOUT"
        return res
    }

    // ---------- 三段式动作 ----------

    private fun postAct(body: String): Resp {
        val req = try { JSONObject(body) } catch (e: Exception) {
            return Resp("ERR", "application/json", json("error" to "BAD_JSON").toString())
        }
        val index = req.optInt("index", -1)
        val action = req.optString("action", "click")
        val expectEpoch = if (req.has("expect_epoch")) req.getLong("expect_epoch") else null
        val e0 = UiTree.epoch.get()
        if (expectEpoch != null && expectEpoch != e0) {
            return Resp("STALE_TREE", "application/json",
                json("error" to "STALE_TREE", "expect" to expectEpoch, "now" to e0).toString())
        }
        if (index < 0) return Resp("ERR", "application/json", json("error" to "BAD_INDEX").toString())

        val node = nthNode(index)
            ?: return Resp("NO_SUCH_NODE", "application/json",
                json("error" to "NO_SUCH_NODE", "index" to index, "epoch" to e0).toString())

        // 段 1：performAction（不需要坐标 ⇒ 没有坐标误差这一项）
        val performed = try {
            performActionOn(node, action)
        } catch (e: Exception) { "EX:" + e.message }

        if (confirm(action, e0, node)) {
            return Resp("OK", "application/json",
                json("stage" to "performAction", "performed" to performed.toString(),
                     "epoch_before" to e0, "epoch_after" to UiTree.epoch.get(),
                     "provenance" to "perform_action").toString())
        }

        // 段 2：降级坐标 gesture（自绘控件/未声明 clickable 时才有意义）
        val r = Rect(); node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) {
            return Resp("ERR", "application/json",
                json("error" to "UNACTIONABLE", "index" to index,
                     "hint" to "节点面积为 0，不吐中心点").toString())
        }
        val cx = (r.left + r.right) / 2
        val cy = (r.top + r.bottom) / 2
        val e1 = UiTree.epoch.get()
        // 原来这里写的是 `lastPkg != pkgAt(e1)`，而 pkgAt 直接 return lastPkg ⇒ 恒为 false，
        // 等于这一项从来没生效过（死代码）。改成真的取一次前后台包名。
        val pkgBefore = (onMain(2000) { foregroundPkg() } as? String) ?: lastPkg
        dispatchGesturePoint(cx, cy, 80L)
        val e2 = UiTree.epoch.get()
        val pkgAfter = (onMain(2000) { foregroundPkg() } as? String) ?: lastPkg
        val confirmedByGeometry = e2 != e1 || pkgAfter != pkgBefore
        if (confirmedByGeometry) {
            return Resp("OK", "application/json",
                json("stage" to "gesture_fallback", "x" to cx, "y" to cy,
                     "provenance" to "node_center",
                     "epoch_before" to e1, "epoch_after" to e2).toString())
        }
        // 段 3：两段都没确认 ⇒ 明确失败，**绝不返回成功**（V12 静默点错必须为 0）
        return Resp("TAP_UNCONFIRMED", "application/json",
            json("error" to "TAP_UNCONFIRMED", "index" to index, "x" to cx, "y" to cy,
                 "pkg" to lastPkg, "epoch" to e2,
                 "hint" to "performAction 与 gesture 都没让界面发生变化；可能点到了不可交互节点，或该页需要真实触摸序列").toString())
    }

    private fun performActionOn(n: AccessibilityNodeInfo, action: String): Boolean = when (action) {
        "click" -> n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        "long_click" -> n.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        "scroll_forward" -> n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        "scroll_backward" -> n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        "focus" -> n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        else -> false
    }

    private fun confirm(action: String, e0: Long, n: AccessibilityNodeInfo): Boolean {
        val deadline = System.currentTimeMillis() + 1200
        while (System.currentTimeMillis() < deadline) {
            if (UiTree.epoch.get() != e0) return true
            if (lastPkg != "" && !sameWindow(n)) return true
            Thread.sleep(60)
        }
        return false
    }

    private fun sameWindow(n: AccessibilityNodeInfo): Boolean = try {
        n.parent != null || n.window == rootInActiveWindow?.window
    } catch (e: Exception) { false }

    /** 按 /ui 的遍历顺序取第 index 个节点（与 phone.py 的序号语义一致） */
    private fun nthNode(index: Int): AccessibilityNodeInfo? {
        val res = onMain {
            val forest = forestOnMain()
            if (forest.isEmpty()) return@onMain null
            val seq = UiTree.sequence(forest)
            if (index < 0 || index >= seq.size) return@onMain null
            seq[index]
        }
        return if (res is AccessibilityNodeInfo) res else null
    }

    // ---------- 坐标动作（只用于自绘区与拖拽）----------

    private fun postTap(body: String): Resp {
        val req = try { JSONObject(body) } catch (e: Exception) {
            return Resp("ERR", "application/json", json("error" to "BAD_JSON").toString())
        }
        val x = req.optInt("x", -1); val y = req.optInt("y", -1)
        val ms = req.optLong("ms", 80L)
        val expectEpoch = if (req.has("expect_epoch")) req.getLong("expect_epoch") else null
        if (x < 0 || y < 0) return Resp("ERR", "application/json", json("error" to "BAD_COORD").toString())
        val (uw, uh) = uiSize()
        if (x >= uw || y >= uh) {
            return Resp("OUT_OF_SCREEN", "application/json",
                json("error" to "OUT_OF_SCREEN", "x" to x, "y" to y, "ui" to "$uw x $uh",
                     "hint" to "坐标必须是 UI 像素；若来自缩放帧，请在 PC 侧用 to_ui_px() 换算后重试").toString())
        }
        if (expectEpoch != null && expectEpoch != UiTree.epoch.get()) {
            return Resp("STALE_TREE", "application/json",
                json("error" to "STALE_TREE", "expect" to expectEpoch, "now" to UiTree.epoch.get()).toString())
        }
        val e1 = UiTree.epoch.get()
        dispatchGesturePoint(x, y, ms)
        // 必须等：dispatchGesture 是异步的，手势要 80ms 才走完、界面再反应。
        // 上一版这里**立刻**读 epoch，于是正常点中了也几乎必然 e2==e1 ⇒ 假报 TAP_UNCONFIRMED
        // （实测：点「已下载的应用」明明跳页了，却返回 TAP_UNCONFIRMED）。
        val e2 = awaitEpochChange(e1, 1200)
        return if (e2 != e1) Resp("OK", "application/json",
            json("x" to x, "y" to y, "epoch_before" to e1, "epoch_after" to e2,
                 "provenance" to req.optString("provenance", "node_center")).toString())
        else Resp("TAP_UNCONFIRMED", "application/json",
            json("error" to "TAP_UNCONFIRMED", "x" to x, "y" to y, "epoch" to e2).toString())
    }

    /** 等 epoch 变化（最多 timeoutMs），返回最终 epoch。手势是异步的，不等就会假报失败。 */
    private fun awaitEpochChange(e0: Long, timeoutMs: Long): Long {
        val deadline = System.currentTimeMillis() + timeoutMs
        var e = UiTree.epoch.get()
        while (e == e0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
            e = UiTree.epoch.get()
        }
        return e
    }

    /** 给界面用：当前前台应用包名（主线程调）。 */
    fun foregroundNow(): String = try { foregroundPkg() } catch (e: Exception) { lastPkg }

    private fun dispatchGesturePoint(x: Int, y: Int, ms: Long): Any? = onMain(12000) {
        val p = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            lineTo(x.toFloat() + 0.5f, y.toFloat() + 0.5f)   // 极小位移，避开"零时长被 WebView 忽略"
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0L, ms.coerceIn(40L, 1500L)))
            .build()
        dispatchGesture(g, null, null)
    }

    private fun postSwipe(body: String): Resp {
        val req = try { JSONObject(body) } catch (e: Exception) {
            return Resp("ERR", "application/json", json("error" to "BAD_JSON").toString())
        }
        val x1 = req.optInt("x1"); val y1 = req.optInt("y1")
        val x2 = req.optInt("x2"); val y2 = req.optInt("y2")
        val ms = req.optLong("ms", 300L)
        val e1 = UiTree.epoch.get()
        onMain(15000) {
            val p = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
            dispatchGesture(GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0L, ms.coerceIn(80L, 3000L)))
                .build(), null, null)
        }
        val e2 = awaitEpochChange(e1, 1200)
        return Resp(if (e2 != e1) "OK" else "TAP_UNCONFIRMED", "application/json",
            json("epoch_before" to e1, "epoch_after" to e2).toString())
    }

    private fun postKey(body: String): Resp {
        val name = try { JSONObject(body).optString("key", "back") } catch (e: Exception) { "back" }
        val g = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> -1
        }
        if (g < 0) return Resp("ERR", "application/json", json("error" to "BAD_KEY", "key" to name).toString())
        val pkg0 = (onMain(2000) { foregroundPkg() } as? String) ?: lastPkg
        val ok = try { onMain(4000) { performGlobalAction(g) } as? Boolean ?: false } catch (e: Exception) { false }
        // 等前台真的变了再回。不等的话上层紧接着读 /state 会读到**旧**包名：
        // 实测 `batch` 里 `key:back` + `expect-pkg:com.miui.home` 因此误判失败
        // （adb 路径碰巧没事，因为 `input keyevent` 自己就要 300~500ms，把这段延迟掩盖掉了）。
        val t0 = System.currentTimeMillis()
        var pkg1 = pkg0
        while (System.currentTimeMillis() - t0 < 900) {
            Thread.sleep(60)
            pkg1 = (onMain(2000) { foregroundPkg() } as? String) ?: lastPkg
            if (pkg1 != pkg0) break
        }
        return Resp(if (ok) "OK" else "ERR", "application/json",
            json("key" to name, "performed" to ok, "pkg_before" to pkg0, "pkg_after" to pkg1,
                 "waited_ms" to (System.currentTimeMillis() - t0)).toString())
    }

    private fun postText(body: String): Resp {
        val req = try { JSONObject(body) } catch (e: Exception) {
            return Resp("ERR", "application/json", json("error" to "BAD_JSON").toString())
        }
        val text = req.optString("text")
        val index = req.optInt("index", -1)
        val target = if (index >= 0) nthNode(index) else findEditable()
        if (target == null) {
            return Resp("NO_EDITABLE", "application/json",
                json("error" to "NO_EDITABLE", "hint" to "当前窗口的聚焦节点不可编辑；先 /act focus 或 /tap 点输入框").toString())
        }
        val b = android.os.Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        val ok = try { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b) } catch (e: Exception) { false }
        if (!ok) return Resp("TYPE_FAILED", "application/json",
            json("error" to "TYPE_FAILED", "index" to index).toString())
        // 回读：写了不等于写进去了
        val now = try { target.text?.toString() ?: "" } catch (e: Exception) { "" }
        return if (now == text) Resp("OK", "application/json", json("len" to text.length).toString())
        else Resp("TYPE_UNCONFIRMED", "application/json",
            json("error" to "TYPE_UNCONFIRMED", "want" to text.length, "got" to now.length).toString())
    }

    /** 改设备别名（多机时用 `ph -d 客厅机` 区分）。空别名 = 恢复默认（型号+id后4位）。 */
    private fun postAlias(body: String): Resp {
        val a = try { JSONObject(body).optString("alias", "") } catch (e: Exception) { "" }
        AgentPrefs.setAlias(this, a)
        return jsonResp(json("alias" to AgentPrefs.displayAlias(this),
                             "custom" to AgentPrefs.alias(this)))
    }

    private fun findEditable(): AccessibilityNodeInfo? {
        val res = onMain {
            val forest = forestOnMain()
            // 必须先看**应用窗口**：forest 的第一扇窗可能是输入法，往输入法自己的输入框里写
            // 会返回"写入成功、回读一致"，但 App 的搜索框其实一个字都没进（实测踩过）。
            val appRoot = appWindow()?.root ?: forest.firstOrNull()?.node
            val first = appRoot ?: return@onMain null
            first.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { it.isEditable || it.className?.toString()?.contains("EditText", true) == true }
                ?: run {
                    // 焦点不在应用窗（授权弹窗/别的包抢了焦点）时，扫整个窗口森林，但**跳过输入法窗**
                    val stack = ArrayDeque<AccessibilityNodeInfo>()
                    for (w in forest) {
                        val isIme = try {
                            w.node.packageName?.toString()?.contains("input", true) == true
                        } catch (e: Exception) { false }
                        if (!isIme) stack.addLast(w.node)
                    }
                    var hit: AccessibilityNodeInfo? = null
                    var guard = 0
                    while (stack.isNotEmpty() && hit == null && guard < 400) {
                        guard++
                        val c = stack.removeFirst()
                        // 不可见节点不能当输入目标（/text 打进去等于写进了看不见的框，回读还可能"成功"）
                        val vis = try { c.isVisibleToUser } catch (e: Exception) { true }
                        if (!vis) continue
                        if (c.isEditable || c.className?.toString()?.contains("EditText", true) == true) hit = c
                        else for (i in 0 until c.childCount) c.getChild(i)?.let { stack.addLast(it) }
                    }
                    hit
                }
        }
        return res as? AccessibilityNodeInfo
    }

    // ---------- 能力与自检 ----------

    private fun uiSize(): Pair<Int, Int> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val b = wm.currentWindowMetrics.bounds
                Pair(b.width(), b.height())
            } else {
                @Suppress("DEPRECATION")
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } catch (e: Exception) {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun uiSizeJson(): JSONObject {
        val (w, h) = uiSize()
        return JSONObject().put("w", w).put("h", h)
            .put("density", resources.displayMetrics.densityDpi)
            .put("font_scale", resources.configuration.fontScale)
    }

    fun androidId(): String = try {
        android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: ""
    } catch (e: Exception) { "" }

    private fun capsPairs(): Array<Pair<String, Any?>> {
        val (w, h) = uiSize()
        return arrayOf(
            "api" to Build.VERSION.SDK_INT,
            "build" to BUILD,                  // 装了哪一版的凭据（免得以为跑的是新包其实是旧的）
            "release" to Build.VERSION.RELEASE,
            "model" to Build.MODEL,
            "brand" to Build.BRAND,
            "ui_w" to w, "ui_h" to h,
            "density" to resources.displayMetrics.densityDpi,
            "font_scale" to resources.configuration.fontScale,
            "support_gesture" to true,          // minSdk 24 已保证
            "support_set_text" to true,
            "support_screenshot" to (Build.VERSION.SDK_INT >= 30),   // takeScreenshot，不需要 MediaProjection
            // 多机区分三件套：别名（人起的）/ android_id（机器唯一）/ ip（当前网段地址）
            "alias" to AgentPrefs.displayAlias(this),
            "alias_custom" to AgentPrefs.alias(this),
            "android_id" to androidId(),
            "ip" to localIp(),
            // 默认口径的两根柱子：flag 开着（含非重要容器）+ 丢不可见节点 = u2 等价树
            "flag_include_not_important" to flagOn(),
            "default_tree" to "visible-only",
            "service_running" to (instance != null),
            "http_error" to (httpError ?: ""),
            "fg_error" to (fgError ?: ""),
        )
    }

    private fun selftestJson(): JSONObject {
        val (w, h) = uiSize()
        val root = currentRoot()
        val forest = currentForest()
        val winDesc = forest.mapIndexed { i, r ->
            val cnt = UiTree.sequence(listOf(r)).size
            "#${i + 1} ${r.node.packageName} ${cnt}节点"
        }.joinToString(" | ")
        val checks = JSONArray()
        fun add(name: String, pass: Boolean, detail: String) {
            checks.put(JSONObject().put("name", name).put("pass", pass).put("detail", detail))
        }
        add("service_enabled", enabledBySystem(),
            if (enabledBySystem()) "系统已启用本无障碍服务" else "设置里没开启（或被 ROM 关闭）")
        add("windows_enum", forest.isNotEmpty(),
            if (forest.size > 1) "枚举到 ${forest.size} 扇窗：$winDesc"
            else "只有 1 扇窗（flagRetrieveInteractiveWindows 可能被 ROM 忽略，或处于沉浸全屏）：$winDesc")
        add("root_readable", root != null,
            if (root == null) "rootInActiveWindow=null（可能是安全窗口/刚切窗口）" else "读到一棵树")
        add("foreground_known", lastPkg.isNotEmpty(), "lastPkg=$lastPkg")
        add("fg_service", fgError == null, fgError ?: "startForeground 成功")
        add("http_bound", httpError == null, httpError ?: "端口 $PORT")
        add("ui_size_known", w > 0 && h > 0, "${w}x$h")
        // 事件通道怎么判，试过两版都不对，第三版才对：
        //   ① 原版 `epoch > 1`：重装后屏幕静止 ⇒ epoch 恒为 1 ⇒ 假红（交接文档已记）。
        //   ② `lastEventAt > 0`：**仍然假红** —— v5 重装后 7 秒内 lastEventAt 一直是 0，
        //      因为静止屏幕根本不会产生事件（实测：等再久也是 0，直到有人滑一下）。
        //   ③ 现在这版：只读地核对"我们向系统要了哪些事件类型"（配置事实，确定性，能自己红），
        //      "事件是否真的在推"必须用**写操作**造一个事件才能验 —— 那是主机侧 A4 的事。
        //      只读自检不该依赖"恰好有人碰过屏幕"，否则同一台机同一份代码会时红时绿。
        val needEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val gotEvents = serviceInfo?.eventTypes ?: 0
        val ageMs = if (lastEventAt > 0L) System.currentTimeMillis() - lastEventAt else -1L
        add("event_types_configured", (gotEvents and needEvents) == needEvents,
            "eventTypes=0x%x 需要=0x%x；last_event_ms=%d age=%dms（仅供参考，不作为判据）"
                .format(gotEvents, needEvents, lastEventAt, ageMs))
        val flagDetail = probeImportantFlag()
        add("important_flag_toggle", importantFlagOk, flagDetail)
        val all = (0 until checks.length()).all { checks.getJSONObject(it).getBoolean("pass") }
        return JSONObject().put("pass", all).put("checks", checks).put("port", PORT)
    }

    @Volatile private var importantFlagOk = false

    private fun flagOn(): Boolean = try {
        ((serviceInfo?.flags ?: 0) and
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS) != 0
    } catch (e: Exception) { false }

    /**
     * 确认 FLAG_INCLUDE_NOT_IMPORTANT_VIEWS 处于开（v5 起它是常驻口径，不是临时开关）。
     *
     * 能力边界必须说清：回读的是 `serviceInfo.flags`（我们刚写进去的值），能证明"本进程没抛异常、
     * 字段被接受"，**不能证明 ROM 真的按新 flag 重新枚举了视图**。后者只能看节点数
     * （主机侧 /ui 与 /ui?full=1 的节点数差，以及 A6 与 u2 的逐节点对比）。
     * 所以 pass 只代表"开关可写且处于开"，detail 里如实写明，不冒充"已生效"。
     */
    private fun probeImportantFlag(): String {
        val before = flagOn()
        val wrote = setImportantFlag(true)
        val onRead = flagOn()
        importantFlagOk = onRead
        return "before=$before wrote=$wrote on_readback=$onRead" +
                (if (importantErr.isNotEmpty()) " err=$importantErr" else "") +
                "（只证明开关可写，不证明 ROM 已按新 flag 重枚举）"
    }

    private fun enabledBySystem(): Boolean {
        // 不能用 getEnabledAccessibilityServiceList() 判：HyperOS 对侧载应用有"受限设置"，
        // 那个枚举会漏掉我们（实测：服务已绑定、能读树，枚举里却查不到 ⇒ 上一版误报 FAIL）。
        // 正解：直接读系统设置里的那串已启用服务列表（普通 App 可读）。
        return try {
            val want = "$packageName/${AgentService::class.java.name}"
            val listed = android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            listed.split(':').any { it.trim() == want } || instance != null
        } catch (e: Exception) {
            instance != null
        }
    }

    /** 点亮屏幕并按需解掉滑动锁（?keep=1 表示 10 分钟内别再灭屏）。
     *  密码/指纹锁解不开——那属于系统安全，App 没有也不该有这个权限，只能如实回报 secure=true。 */
    private fun getWake(query: String): Resp {
        val keepOn = Regex("keep=(1|true)").containsMatchIn(query)
        var screenOn = false
        var keyguardDismissed = false
        var secure = false
        var note = ""
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                "phoneagent:screen"
            )
            wl.acquire(if (keepOn) 10 * 60 * 1000L else 8000L)
            screenOn = true
        } catch (e: Exception) {
            note = "wake failed: ${e.message}"
        }
        try {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            secure = km.isKeyguardSecure
            if (km.isKeyguardLocked && !secure) {
                @Suppress("DEPRECATION")
                val kl = km.newKeyguardLock("phoneagent")
                kl.disableKeyguard()
                keyguardDismissed = true
                // 不长期持有：3 秒后还回去，避免整个 App 生命周期都挂在"免锁"状态
                mainHandler.postDelayed({ try { kl.reenableKeyguard() } catch (_: Exception) {} }, 3000)
            }
        } catch (e: Exception) {
            if (note.isEmpty()) note = "keyguard: ${e.message}"
        }
        return jsonResp(json(
            "screen_on" to screenOn,
            "keyguard_locked" to keyguardDismissed,
            "secure" to secure,
            "keep" to keepOn,
            "note" to note
        ))
    }

    private fun jsonResp(o: JSONObject) = Resp("OK", "application/json", o.toString())

    private fun json(vararg kv: Pair<String, Any?>): JSONObject {
        val o = JSONObject()
        for ((k, v) in kv) o.put(k, v ?: JSONObject.NULL)
        return o
    }

    // ---------------------------------------------------------------- Agent 友好视图

    /**
     * 把无障碍树转成 Agent（LLM）能直接读懂的"屏幕地图"，纯文本，不截图。
     *
     * 为什么 XML 不够友好：Agent 得自己解析 XML、自己筛出可交互元素、自己算坐标——
     * 这三步每步都可能错。/agent_view 把这些事**端侧先做完**，直接吐一份"当前屏幕上
     * 有哪些按钮、输入框、图片、列表项，各自在屏幕上什么位置，能不能点/能不能输入"。
     *
     * 输出格式示例（纯文本，每行一个元素）：
     *   === 屏幕地图 ===
     *   前台: com.example.shop.MainActivity
     *   分辨率: 1080x2400  epoch: 42
     *   总节点: 156  可见: 89  可交互: 23
     *
     *   --- 可交互元素 ---
     *   #3  [按钮]  文本=登录  bounds=(360,1200)-(720,1300)  可点击✓ 可聚焦✓
     *   #5  [输入框] hint=请输入手机号  bounds=(100,800)-(980,900)  可编辑✓ 可聚焦✓
     *   ...
     *
     *   --- 静态文本 ---
     *   #8  [TextView] 文本=欢迎回来  bounds=(360,200)-(720,260)
     *   ...
     *
     * 查询参数:
     *   ?interactive_only=1  —— 只要可交互元素（Agent 最常用，省 token）
     *   ?max=N               —— 限制输出节点数上限（默认 120，防列表页爆）
     */
    private fun getAgentView(query: String): Resp {
        val interactiveOnly = Regex("(?:^|&)interactive_only=(1|true)").containsMatchIn(query)
        val max = Regex("(?:^|&)max=([0-9]+)").find(query)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(10, 500) ?: 120

        val text = onMain(12000) {
            val toggled = setImportantFlag(true) || flagOn()
            val forest = forestOnMain()
            if (forest.isEmpty()) return@onMain null

            val (uw, uh) = uiSize()
            val sb = StringBuilder()
            sb.append("=== 屏幕地图 ===\n")
            sb.append("前台: ").append(foregroundPkg()).append('\n')
            sb.append("分辨率: ").append(uw).append('x').append(uh)
            sb.append("  epoch: ").append(UiTree.epoch.get()).append('\n')

            // 遍历所有可见节点，同时记下它们在/序列里的 index
            val all = UiTree.sequence(forest)
            val nodes = mutableListOf<Pair<Int, android.view.accessibility.AccessibilityNodeInfo>>()
            all.forEachIndexed { i, n ->
                val vis = try { n.isVisibleToUser } catch (e: Exception) { true }
                if (vis) nodes.add(i to n)
            }
            sb.append("总节点: ").append(all.size)
            sb.append("  可见: ").append(nodes.size)
            val interactive = nodes.filter { try { it.second.isClickable || it.second.isEditable || it.second.isFocusable } catch (e: Exception) { false } }
            sb.append("  可交互: ").append(interactive.size)
            sb.append("  flag_include_not_important=").append(if (toggled) 1 else 0)
            sb.append('\n')

            // 只输出前台应用窗口的节点，跳过状态栏/输入法/系统UI——Agent 只关心"当前 App 上有啥"
            val appRoot = appWindow()?.root
            val appNodes = nodes.filter { pair ->
                appRoot == null || isDescendantOf(pair.second, appRoot)
            }

            val show = appNodes.take(max)
            sb.append("\n--- 可交互元素 ---\n")
            var shownCount = 0
            for ((idx, n) in show) {
                val clickable = try { n.isClickable } catch (e: Exception) { false }
                val editable = try { n.isEditable } catch (e: Exception) { false }
                val focusable = try { n.isFocusable } catch (e: Exception) { false }
                val scrollable = try { n.isScrollable } catch (e: Exception) { false }
                val interactive = clickable || editable || focusable || scrollable
                if (!interactive) continue

                val type = classify(n)
                val label = labelOf(n)
                val rc = android.graphics.Rect(); n.getBoundsInScreen(rc)
                val cx = (rc.left + rc.right) / 2
                val cy = (rc.top + rc.bottom) / 2

                sb.append('#').append(idx).append("  [").append(type).append("] ")
                if (label.isNotEmpty()) sb.append(label.padEnd(24))
                sb.append("bounds=(").append(rc.left).append(',').append(rc.top)
                  .append(")-(").append(rc.right).append(',').append(rc.bottom).append(')')
                sb.append("  中心=(").append(cx).append(',').append(cy).append(')')
                sb.append("  点击✓".takeIf { clickable } ?: "  点击✗")
                sb.append("  可编辑✓".takeIf { editable } ?: "  可编辑✗")
                sb.append("  可聚焦✓".takeIf { focusable } ?: "  可聚焦✗")
                sb.append("  可滚动✓".takeIf { scrollable } ?: "  可滚动✗")
                sb.append('\n')
                shownCount++
            }
            if (shownCount == 0) sb.append("（当前页面没有可交互元素，可能是纯文本或安全窗口）\n")

            if (!interactiveOnly) {
                sb.append("\n--- 静态文本 ---\n")
                var textCount = 0
                for ((idx, n) in show) {
                    val clickable = try { n.isClickable } catch (e: Exception) { false }
                    val editable = try { n.isEditable } catch (e: Exception) { false }
                    val text = try { n.text?.toString()?.trim() } catch (e: Exception) { null }
                    val desc = try { n.contentDescription?.toString()?.trim() } catch (e: Exception) { null }
                    if (clickable || editable) continue
                    val content = text ?: desc
                    if (content.isNullOrEmpty()) continue

                    val rc = android.graphics.Rect(); n.getBoundsInScreen(rc)
                    val type = try { n.className?.toString()?.substringAfterLast('.') ?: "Node" } catch (e: Exception) { "Node" }
                    sb.append('#').append(idx).append("  [").append(type).append("] ")
                    sb.append(content.take(60))
                    sb.append("  @(").append(rc.left).append(',').append(rc.top).append(")\n")
                    textCount++
                    if (textCount >= 40) break  // 静态文本太多也没用，限一下
                }
                if (textCount == 0) sb.append("（没有额外静态文本）\n")
            }

            sb.append("\n--- Agent 操作速查 ---\n")
            sb.append("POST /act    {\"index\":N}        按序号点（最准）\n")
            sb.append("POST /tap    {\"x\":X,\"y\":Y}    按坐标点（自绘界面兜底）\n")
            sb.append("POST /text   {\"text\":\"xxx\"}    写文字（焦点已在输入框上）\n")
            sb.append("POST /swipe  {\"x1\":.. ,\"x2\":.. ,\"y1\":.. ,\"y2\":.. ,\"ms\":300}  滑动\n")
            sb.append("POST /key    {\"key\":\"back\"}    back/home/recents/notifications\n")
            sb.append("GET  /frame  (无参)              截图兜底（不推荐优先用）\n")
            sb.append("GET  /fingerprint               快速判断页面变没变\n")

            sb.append("\n提示: 选准了元素后，用 POST /act 最稳；/act 失败再降级到 /tap 坐标点。\n")
            sb.append("epoch 每次页面变化会自动递增，你的请求里可以带 expect_epoch 来保护不操作旧页面。\n")

            sb.toString()
        }
        if (text !is String) return Resp("NO_ROOT", "application/json",
            json("error" to "NO_ROOT",
                 "hint" to "无障碍未连接或当前窗口不可读").toString())
        return Resp("OK", "text/plain; charset=utf-8", text)
    }

    /** 判断 child 是否在 parent 的子树里（含自身） */
    private fun isDescendantOf(child: android.view.accessibility.AccessibilityNodeInfo,
                                parent: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        var cur: android.view.accessibility.AccessibilityNodeInfo? = child
        while (cur != null) {
            if (cur === parent) return true
            cur = cur.parent
        }
        return false
    }

    /** 把节点的 class 转成人类可读的类型标签 */
    private fun classify(n: android.view.accessibility.AccessibilityNodeInfo): String {
        val cls = try { n.className?.toString()?.substringAfterLast('.') ?: "" } catch (e: Exception) { "" }
        val editable = try { n.isEditable } catch (e: Exception) { false }
        val scrollable = try { n.isScrollable } catch (e: Exception) { false }
        val clickable = try { n.isClickable } catch (e: Exception) { false }
        return when {
            editable -> "输入框"
            scrollable -> "可滚动区域"
            clickable && cls.contains("Button") -> "按钮"
            clickable && cls.contains("Image") -> "图片"
            clickable -> cls.ifEmpty { "点击区域" }
            cls.contains("EditText") -> "输入框"
            cls.contains("Button") -> "按钮"
            cls.contains("Image") -> "图片"
            cls.contains("TextView") -> "文本"
            cls.contains("Layout") -> "容器"
            else -> cls.ifEmpty { "节点" }
        }
    }

    /** 节点的人类可读标签：优先 text，次 contentDescription，最后 hint */
    private fun labelOf(n: android.view.accessibility.AccessibilityNodeInfo): String {
        val text = try { n.text?.toString()?.trim() } catch (e: Exception) { null }
        val desc = try { n.contentDescription?.toString()?.trim() } catch (e: Exception) { null }
        val hint = try { n.hintText?.toString()?.trim() } catch (e: Exception) { null }
        val raw = when {
            !text.isNullOrEmpty() -> text
            !desc.isNullOrEmpty() -> "desc=$desc"
            !hint.isNullOrEmpty() -> "hint=$hint"
            else -> ""
        }
        return if (raw.length > 40) raw.take(37) + "..." else raw
    }
}
