package com.zpq.phoneagent

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 极简版主界面。三件事一眼看完：
 *   1. 服务在不在跑（状态灯 + 地址）
 *   2. 4 位 token（生成/重置/复制）
 *   3. 权限 checklist（开了多少）
 */
class MainActivity : android.app.Activity() {

    // 设计令牌
    private val cBg = 0xFFF5F6FA.toInt()
    private val cCard = 0xFFFFFFFF.toInt()
    private val cText = 0xFF0F172A.toInt()
    private val cMuted = 0xFF94A3B8.toInt()
    private val cPrimary = 0xFF2563EB.toInt()
    private val cOk = 0xFF16A34A.toInt()
    private val cBad = 0xFFDC2626.toInt()
    private val cWarn = 0xFFF59E0B.toInt()
    private val cGray = 0xFFCBD5E1.toInt()

    private fun dp(v: Int) = (resources.displayMetrics.density * v).toInt()
    private fun rounded(color: Int, r: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; cornerRadius = dp(r).toFloat(); setColor(color)
    }
    private fun roundedStroked(color: Int, r: Int, stroke: Int, strokeColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE; cornerRadius = dp(r).toFloat(); setColor(color)
        setStroke(dp(stroke), strokeColor)
    }

    // UI 引用
    private lateinit var dotStatus: View
    private lateinit var txtStatus: TextView
    private lateinit var txtAddr: TextView
    private lateinit var txtToken: TextView
    private lateinit var btnResetToken: Button
    private lateinit var btnMainAction: Button
    private lateinit var btnSecureHint: TextView   // "需要电脑跑 adb pm grant" 提示
    private lateinit var txtVersion: TextView
    private lateinit var grantItems: LinearLayout
    private var grantSig = ""
    private var curTab = 0

    private fun label(s: String) = TextView(this).apply {
        text = s; textSize = 12f; setTextColor(cMuted); letterSpacing = 0.04f
    }
    private fun body(s: CharSequence, size: Float = 14f, color: Int = cText, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    private fun gap(h: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = rounded(cCard, 16)
        setPadding(dp(16), dp(16), dp(16), dp(16)); elevation = dp(2).toFloat()
    }
    private fun btn(label: String, primary: Boolean, height: Int = 44, disabled: Boolean = false,
                    onClick: () -> Unit = {}) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 14f; stateListAnimator = null
        setTextColor(if (disabled) cGray else if (primary) Color.WHITE else cPrimary)
        background = if (disabled) rounded(cGray, 10)
                     else if (primary) rounded(cPrimary, 10)
                     else roundedStroked(Color.TRANSPARENT, 10, 1, cPrimary)
        minHeight = dp(height); isEnabled = !disabled; setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply { setBackgroundColor(cBg) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(32))
        }

        // ====== Tab Bar ======
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pageMaker = { LinearLayout(this).apply { orientation = LinearLayout.VERTICAL } }
        val pages = listOf(pageMaker(), pageMaker(), pageMaker())
        val tabs = listOf("概览", "权限", "设置")
        val tabBtns = mutableListOf<Button>()
        tabs.forEachIndexed { i, t ->
            val b = Button(this).apply {
                text = t; isAllCaps = false; textSize = 14f; stateListAnimator = null
                minHeight = dp(38)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply { if (i > 0) leftMargin = dp(6) }
                setOnClickListener { selectTab(i, pages, tabBtns) }
            }
            tabBtns.add(b)
            tabBar.addView(b)
        }
        root.addView(tabBar); root.addView(gap(14))

        // ====== Tab 1: 概览 ======
        val p1 = pages[0]

        // 状态卡
        val statusCard = card()
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        dotStatus = View(this).apply {
            background = rounded(cMuted, 6)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) }
        }
        txtStatus = body("检查中…", 15f, cText, true)
        statusRow.addView(dotStatus); statusRow.addView(txtStatus)
        statusCard.addView(statusRow)
        statusCard.addView(gap(8))
        txtAddr = body("—", 22f, cPrimary, true).apply {
            typeface = android.graphics.Typeface.MONOSPACE
        }
        statusCard.addView(txtAddr)
        p1.addView(statusCard); p1.addView(gap(12))

        // token 卡
        val tokenCard = card()
        tokenCard.addView(label("Token（Agent 用这个连过来）"))
        txtToken = body("", 28f, cText, true).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(0, dp(6), 0, 0)
            setOnLongClickListener { copyToken(); true }
        }
        tokenCard.addView(txtToken)
        tokenCard.addView(gap(10))
        val tokenRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tokenRow.addView(btn("复制", false) { copyToken() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        })
        tokenRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        btnResetToken = btn("生成 token", true) { toggleToken() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        }
        tokenRow.addView(btnResetToken)
        tokenCard.addView(tokenRow)
        p1.addView(tokenCard); p1.addView(gap(12))

        // 主操作卡：启停服务 + secure 提示
        val actCard = card()
        btnMainAction = btn("启动服务", true) { toggleService() }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        }
        actCard.addView(btnMainAction)
        btnSecureHint = body("", 11f, cMuted).apply { setPadding(0, dp(8), 0, 0) }
        actCard.addView(btnSecureHint)
        p1.addView(actCard); p1.addView(gap(12))

        // 开无障碍快捷（万一 secure 没拿到）
        p1.addView(btn("无障碍设置", false) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)) })

        // ====== Tab 2: 权限 ======
        val p2 = pages[1]
        val grantCard = card()
        grantCard.addView(body("需要开启的权限", 14f, cText, true))
        grantCard.addView(gap(10))
        grantItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        grantCard.addView(grantItems)
        grantCard.addView(gap(12))
        // 一键开/关（v14 的队列流程，v23 新 UI 里补回来）
        val grantBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        grantBtnRow.addView(btn("一键开启", true) { GrantCenter.start(this@MainActivity, true); refresh() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        })
        grantBtnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        grantBtnRow.addView(btn("一键关闭", false) { GrantCenter.start(this@MainActivity, false); refresh() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        })
        grantCard.addView(grantBtnRow)
        grantCard.addView(gap(10))
        // 自启动那行特殊处理：检测不到就让用户手动确认
        grantCard.addView(btn("一键检查并提示", false) {
            refresh()
            // 自启动：Provider 查不到（UNKNOWN）或明确未开时，让用户确认/跳系统页
            if (GrantCenter.items(this@MainActivity).find { it.key == "autostart" }?.state != GrantCenter.ON
                && !AgentPrefs.autostartAck(this@MainActivity)) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("自启动状态")
                    .setMessage("安全中心读不到自启动列表。\n\n请确认：你已经在系统设置里把「顺手」加到自启动列表了吗？")
                    .setPositiveButton("已开启") { _, _ ->
                        AgentPrefs.setAutostartAck(this@MainActivity, true)
                        Toast.makeText(this@MainActivity, "好，按已开显示", Toast.LENGTH_SHORT).show()
                        refresh()
                    }
                    .setNegativeButton("没开，帮我打开") { _, _ ->
                        GrantCenter.openOne(this@MainActivity, "autostart")
                    }
                    .show()
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)) })
        p2.addView(grantCard)

        // ====== Tab 3: 设置 ======
        val p3 = pages[2]
        val setCard = card()
        setCard.addView(body("调试 & 重置", 14f, cText, true))
        setCard.addView(gap(10))

        // 设备别名：多台同型号手机靠它区分（ph -d 别名）
        setCard.addView(label("设备别名（电脑端 ph -d 用它选机）"))
        val aliasEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            setText(AgentPrefs.alias(this@MainActivity))
            hint = AgentPrefs.defaultAlias(this@MainActivity)
            textSize = 15f
            setTextColor(cText)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedStroked(Color.TRANSPARENT, 8, 1, cGray)
        }
        setCard.addView(aliasEdit)
        setCard.addView(gap(8))
        setCard.addView(btn("保存别名", true) {
            AgentPrefs.setAlias(this@MainActivity, aliasEdit.text.toString())
            Toast.makeText(this@MainActivity, "别名已保存", Toast.LENGTH_SHORT).show()
            refresh()
        }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)) })
        setCard.addView(gap(14))

        setCard.addView(btn("重置所有设置", false) {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("确认重置？")
                .setMessage("会清掉 token、别名、自启动确认标记。\n覆盖安装不会丢，但你主动要重置的话点 OK。")
                .setPositiveButton("重置") { _, _ ->
                    AgentPrefs.resetAll(this@MainActivity)
                    Toast.makeText(this@MainActivity, "已重置", Toast.LENGTH_SHORT).show()
                    refresh()
                }.setNegativeButton("取消", null).show()
        }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)) })
        setCard.addView(gap(10))
        setCard.addView(btn("从剪贴板粘贴 token", false) {
            try {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()?.trim().orEmpty()
                if (t.length == 4 && t.all { it.isDigit() }) {
                    AgentPrefs.setToken(this@MainActivity, t)
                    Toast.makeText(this@MainActivity, "已粘贴 token $t", Toast.LENGTH_SHORT).show()
                    refresh()
                } else {
                    Toast.makeText(this@MainActivity, "剪贴板里没有 4 位 token", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "读剪贴板失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)) })
        setCard.addView(gap(14))
        txtVersion = body("", 12f, cMuted).apply { gravity = Gravity.CENTER }
        setCard.addView(txtVersion)
        p3.addView(setCard)

        // 把所有页加进 root
        pages.forEach { root.addView(it) }

        scroll.addView(root)
        setContentView(scroll)

        selectTab(0, pages, tabBtns)
        refresh()

        // v24 自愈：覆盖安装后无障碍常处于"半绑定"（settings 里显示已启用，但服务实例拿到的
        // AccessibilityServiceInfo 是空壳：eventTypes=0 ⇒ 不派发事件、rootInActiveWindow=null、
        // takeScreenshot 直接失败，对外表现为 /agent_view 和 /frame 全 400 NO_ROOT）。
        // 这里在 App 启动时自检一次，发现空壳就自动做一次"关→开"等价的 rebind，
        // 用户不用再去设置里手动 toggle。
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                if (AgentService.isRunning() && (AgentService.instance?.serviceInfo?.eventTypes ?: 0) == 0) {
                    AgentService.rebind(applicationContext)
                    android.widget.Toast.makeText(this,
                        "无障碍半绑定，已自动重连", android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {}
        }, 1500)
    }

    // ---------------------------------------------------------------- Tab 切换

    private fun selectTab(i: Int, pages: List<LinearLayout>, btns: List<Button>) {
        curTab = i
        pages.forEachIndexed { idx, p -> p.visibility = if (idx == i) View.VISIBLE else View.GONE }
        btns.forEachIndexed { idx, b ->
            val on = idx == i
            b.background = if (on) rounded(cPrimary, 10) else rounded(cGray, 10)
            b.setTextColor(if (on) Color.WHITE else cMuted)
        }
    }

    // ---------------------------------------------------------------- 核心动作

    /** 启停服务：
     *  - 有 secure → 直写 Secure settings 秒切
     *  - 没 secure → 弹提示 + 跳无障碍设置页
     */
    private fun toggleService() {
        val secure = GrantCenter.hasSecure(this)
        val enabled = AgentService.isRunning()
        if (enabled) {
            // 停止
            if (secure) {
                AgentService.stop(this)
                Toast.makeText(this, "已停止", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "去系统设置把顺手关掉", Toast.LENGTH_LONG).show()
            }
        } else {
            // 启动
            if (secure) {
                AgentService.start(this)
                Toast.makeText(this, "正在启动…", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(this, "去系统设置打开顺手", Toast.LENGTH_LONG).show()
            }
        }
        refresh()
    }

    /** token 按钮：没 token → 生成（直接生成），有 token → 重置（二次确认） */
    private fun toggleToken() {
        val t = AgentPrefs.token(this)
        if (t.isEmpty()) {
            val new = AgentPrefs.generate4Digit()
            AgentPrefs.setToken(this, new)
            Toast.makeText(this, "已生成 token $new（已复制到剪贴板）", Toast.LENGTH_LONG).show()
            copyToken(new)
            refresh()
        } else {
            AlertDialog.Builder(this)
                .setTitle("重置 token？")
                .setMessage("旧 token 立刻失效，需要把新的告诉 Agent 端。")
                .setPositiveButton("重置") { _, _ ->
                    val new = AgentPrefs.generate4Digit()
                    AgentPrefs.setToken(this@MainActivity, new)
                    Toast.makeText(this@MainActivity, "新 token $new（已复制）", Toast.LENGTH_LONG).show()
                    copyToken(new)
                    refresh()
                }.setNegativeButton("取消", null).show()
        }
    }

    private fun copyToken(t: String = AgentPrefs.token(this)) {
        if (t.isEmpty()) { Toast.makeText(this, "还没有 token", Toast.LENGTH_SHORT).show(); return }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("token", t))
        Toast.makeText(this, "token $t 已复制", Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- 刷新

    private fun refresh() {
        val ip = AgentService.localIp()
        txtAddr.text = if (ip.isEmpty()) "未连 WiFi" else "$ip:${AgentService.PORT}"

        // 运行状态：三取二校验
        val hasInstance = AgentService.isRunning()
        val http = AgentService.isListening()
        val svcName = "com.zpq.phoneagent/com.zpq.phoneagent.AgentService"
        val svcInList = (Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: "").split(':').map { it.trim() }.contains(svcName)
        val svcEnabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1

        val running = hasInstance && http && svcInList && svcEnabled
        val partial = (hasInstance || svcInList) && !running

        dotStatus.background = rounded(if (running) cOk else if (partial) cWarn else cBad, 6)
        txtStatus.text = when {
            running -> "服务运行中"
            partial -> "部分就绪"
            else -> "服务未运行"
        }
        txtStatus.setTextColor(when {
            running -> cText; partial -> cWarn; else -> cBad
        })

        // 主按钮：状态驱动
        val secure = GrantCenter.hasSecure(this)
        btnMainAction.isEnabled = true; btnMainAction.background = null
        btnSecureHint.text = ""
        when {
            running -> {
                btnMainAction.text = "停止服务"
                btnMainAction.setTextColor(Color.WHITE); btnMainAction.background = rounded(cBad, 10)
            }
            secure -> {
                btnMainAction.text = "启动服务"
                btnMainAction.setTextColor(Color.WHITE); btnMainAction.background = rounded(cPrimary, 10)
            }
            else -> {
                btnMainAction.text = "启动服务（需开无障碍）"
                btnMainAction.setTextColor(Color.WHITE); btnMainAction.background = rounded(cWarn, 10)
                btnSecureHint.text = "提示：没拿到直写权限，点这个会跳系统设置。电脑可跑：adb pm grant com.zpq.phoneagent android.permission.WRITE_SECURE_SETTINGS"
            }
        }

        // token 显示 + 按钮状态
        val t = AgentPrefs.token(this)
        if (t.isEmpty()) {
            txtToken.text = "——"
            txtToken.setTextColor(cGray)
            btnResetToken.text = "生成 token"
        } else {
            txtToken.text = t
            txtToken.setTextColor(cText)
            btnResetToken.text = "重置 token"
        }

        // 权限清单（只在状态变化时重建）
        val items = GrantCenter.items(this)
        val sig = items.joinToString("|") { "${it.key}:${it.state}" } +
                  "|" + GrantCenter.hasSecure(this)
        if (sig != grantSig) {
            grantSig = sig; grantItems.removeAllViews()
            for (it in items) grantItems.addView(grantRow(it))
            if (!GrantCenter.hasSecure(this)) {
                grantItems.addView(gap(8))
                grantItems.addView(body(
                    "电脑可跑 adb pm grant com.zpq.phoneagent android.permission.WRITE_SECURE_SETTINGS\n" +
                    "拿到后上面几项就能直写秒切", 11f, cMuted))
            }
        }

        // 版本
        val b = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }
        txtVersion.text = "v$b · build ${AgentService.buildName()} · alias ${AgentPrefs.displayAlias(this)}"
    }

    private fun grantRow(item: GrantCenter.Item): LinearLayout {
        val mark = when (item.state) {
            GrantCenter.ON -> "✅ 已开"
            GrantCenter.OFF -> "⚠️ 未开"
            else -> "— 检测不到"
        }
        val color = when (item.state) {
            GrantCenter.ON -> cOk; GrantCenter.OFF -> cBad; else -> cWarn
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(body(mark, 13f, color).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { width = dp(72) }
            })
            addView(body(item.title, 13f, cText).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(body("›", 16f, cMuted).apply { setPadding(dp(12), 0, 0, 0); setOnClickListener {
                if (item.state != GrantCenter.ON) {
                    if (!GrantCenter.openOne(this@MainActivity, item.key))
                        Toast.makeText(this@MainActivity, "跳不到系统页，去应用详情里找", Toast.LENGTH_SHORT).show()
                }
            }})
        }
    }

    // ---------------------------------------------------------------- 生命周期

    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); ticker.postDelayed(this, 2500) }
    }

    override fun onResume() {
        super.onResume()
        ticker.removeCallbacks(tick)
        refresh()
        Handler(Looper.getMainLooper()).postDelayed({ refresh() }, 800)  // 二次刷（等 AgentService 启动）
        ticker.postDelayed(tick, 2500)
        GrantCenter.resume(this)
    }
    override fun onPause() { super.onPause(); ticker.removeCallbacks(tick) }
}
