package com.zpq.phoneagent

import android.content.Context
import kotlin.random.Random

/** token 存本地 SharedPreferences。
 *  4 位纯数字，足够防邻居蹭用，又好记得住。
 *  未设置 token 时 HTTP 不做鉴权（局域网内方便测试）。 */
object AgentPrefs {
    private const val FILE = "agent"
    private const val KEY_TOKEN = "token"
    private const val KEY_ALIAS = "alias"
    private const val KEY_AUTOSTART_ACK = "autostart_ack"  // 用户确认过"自启动已开"

    fun token(c: Context): String =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_TOKEN, "") ?: ""
    fun setToken(c: Context, v: String) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, v.trim()).apply()
    }

    /** 生成一个 4 位纯数字 token（1000-9999）。 */
    fun generate4Digit(): String = (1000..9999).random().toString()

    fun alias(c: Context): String =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY_ALIAS, "")?.trim() ?: ""
    fun setAlias(c: Context, v: String) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY_ALIAS, v.trim()).apply()
    }

    /** 用户确认过自启动已开（用于灰色兜底）。 */
    fun autostartAck(c: Context): Boolean =
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_AUTOSTART_ACK, false)
    fun setAutostartAck(c: Context, v: Boolean) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTOSTART_ACK, v).apply()
    }

    fun defaultAlias(c: Context): String {
        val id = try {
            android.provider.Settings.Secure.getString(c.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID) ?: ""
        } catch (e: Exception) { "" }
        val tail = if (id.length >= 4) id.takeLast(4) else id
        return (android.os.Build.MODEL ?: "phone") + "-" + tail
    }

    fun displayAlias(c: Context): String = alias(c).ifEmpty { defaultAlias(c) }

    /** 一键重置所有（debug 用）。 */
    fun resetAll(c: Context) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
