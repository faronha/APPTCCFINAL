package com.anonymous.nova.optimizer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

class CacheBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        Log.e("NOVA_AS", "CacheBroadcastReceiver onReceive: action=${intent?.action} extras=${intent?.extras}")
        val pkg = intent?.getStringExtra(CacheAccessibilityService.EXTRA_PKG)
        val svc = CacheAccessibilityService.instance
        if (svc != null && pkg != null) {
            Log.e("NOVA_AS", "CacheBroadcastReceiver: delegating to CacheAccessibilityService for $pkg")
            svc.clearCacheForPackage(pkg)
            return
        }

        // If service not connected, guide user to enable Accessibility (best-effort)
        try {
            Log.e("NOVA_AS", "CacheBroadcastReceiver: service instance null, opening Accessibility settings")
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context?.startActivity(i)
        } catch (e: Exception) {
            Log.w("NOVA_AS", "CacheBroadcastReceiver failed to open settings: ${e.message}")
        }
    }
}
