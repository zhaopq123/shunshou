package com.zpq.phoneagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log

/**
 * PackageInstaller session.commit 的回调广播接收器。
 * 包安装完成后系统会广播，这里负责：
 *   1. 解析 EXTRA_STATUS_CODE：成功/失败
 *   2. 打开主界面让用户看到"已更新"
 *
 * 注：MIUI 的 PackageInstaller 可能不广播自定义 action（它会弹安装确认对话框让用户点），
 * 这时覆盖更新会在用户点击后系统自己完成；这里的 receiver 是给原生 Android / AOSP 用的。
 */
class SelfUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val statusMsg = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "SUCCESS"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "PENDING_USER_ACTION"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "ABORTED"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "INCOMPATIBLE"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "CONFLICT"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "STORAGE"
            PackageInstaller.STATUS_FAILURE -> "FAILURE"
            else -> "status=$status"
        }
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        Log.i("SelfUpdate", "install $statusMsg $msg")

        // 拉起主界面让用户看到结果
        val main = Intent(ctx, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra("update_status", statusMsg)
        }
        try { ctx.startActivity(main) } catch (_: Exception) {}
    }
}
