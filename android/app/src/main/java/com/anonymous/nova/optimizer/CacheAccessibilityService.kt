package com.pulseX.com.optimizer

import android.accessibilityservice.AccessibilityService
import java.io.File
import android.util.Log
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.Executors

class CacheAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_CLEAR_CACHE = "com.pulseX.com.ACTION_CLEAR_CACHE"
        const val ACTION_CLEAR_CACHE_RESULT = "com.pulseX.com.ACTION_CLEAR_CACHE_RESULT"
        const val EXTRA_PKG = "packageName"
        @Volatile
        var instance: CacheAccessibilityService? = null
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.e("NOVA_AS", "onReceive: intent=${intent?.action} extras=${intent?.extras}")
            if (intent == null) return
            if (intent.action == ACTION_CLEAR_CACHE) {
                val pkg = intent.getStringExtra(EXTRA_PKG) ?: return
                Log.e("NOVA_AS", "onReceive: ACTION_CLEAR_CACHE for pkg=$pkg - dispatching executor")
                executor.execute { performClearCacheForPackage(pkg) }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        registerReceiver(receiver, IntentFilter(ACTION_CLEAR_CACHE))
        Log.i("CacheAccessibilityService", "onServiceConnected: service connected and receiver registered")
        Log.e("NOVA_AS", "onServiceConnected: service connected and receiver registered")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        try {
            unregisterReceiver(receiver)
        } catch (e: Exception) {
        }
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // no-op; we query window content when needed
    }

    override fun onInterrupt() {
        // no-op
    }

    private fun performClearCacheForPackage(pkg: String) {
        Log.i("CacheAccessibilityService", "performClearCacheForPackage: start for $pkg")
        Log.e("NOVA_AS", "performClearCacheForPackage: start for $pkg")
        // compute before size (best-effort)
        var beforeSize = 0L
        try { beforeSize = computeDirSize(File("/data/data/$pkg/cache")) } catch (_: Throwable) { beforeSize = 0L }
        // Step 1: open the app details settings
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)

        // Step 2: wait a bit for the settings activity to appear and then try to find "Clear cache" button
        try {
            Thread.sleep(1000)
        } catch (e: InterruptedException) {
        }

        // Try multiple times to find and click a node with common texts
        val candidates = listOf("Clear cache", "Clear storage", "Limpar cache", "Limpar armazenamento", "Storage & cache", "Storage")

        var clicked = false
        for (attempt in 0 until 8) {
            val root = rootInActiveWindow ?: null
            Log.d("CacheAccessibilityService", "attempt $attempt: root=${if (root==null) "null" else "ok"}")
            if (root != null) {
                for (text in candidates) {
                    val nodes = root.findAccessibilityNodeInfosByText(text)
                    Log.d("CacheAccessibilityService", "searching for text=[$text], found=${nodes?.size ?: 0}")
                    if (nodes != null && nodes.isNotEmpty()) {
                        for (n in nodes) {
                            try {
                                if (n.isClickable) {
                                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    clicked = true
                                    Log.i("CacheAccessibilityService", "clicked node directly for text=$text")
                                    break
                                } else {
                                    var parent = n.parent
                                    while (parent != null) {
                                        if (parent.isClickable) {
                                            parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                            clicked = true
                                            Log.i("CacheAccessibilityService", "clicked parent node for text=$text")
                                            break
                                        }
                                        parent = parent.parent
                                    }
                                    if (clicked) break
                                }
                            } catch (e: Exception) {
                                Log.w("CacheAccessibilityService", "click attempt failed for text=$text: ${e.message}")
                            }
                        }
                    }
                    if (clicked) break
                }
            }
            if (clicked) break
            try {
                Thread.sleep(700)
            } catch (e: InterruptedException) {
            }
        }

        // If we clicked "Storage" or navigated into storage page, try again to click clear cache
        if (!clicked) {
            // Try searching again for "Clear cache" after a short wait
            try { Thread.sleep(800) } catch (e: InterruptedException) {}
            val root2 = rootInActiveWindow
            Log.d("CacheAccessibilityService", "post-navigation root2=${if (root2==null) "null" else "ok"}")
            if (root2 != null) {
                for (text in listOf("Clear cache", "Limpar cache")) {
                    val nodes = root2.findAccessibilityNodeInfosByText(text)
                    if (nodes != null && nodes.isNotEmpty()) {
                        for (n in nodes) {
                            if (n.isClickable) {
                                n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                clicked = true
                                break
                            }
                        }
                    }
                    if (clicked) break
                }
            }
        }

        // Optionally, navigate back to the app after attempt
        mainHandler.postDelayed({ performGlobalAction(GLOBAL_ACTION_BACK); Log.i("CacheAccessibilityService", "performClearCacheForPackage: done for $pkg, clicked=$clicked") }, 500)

        // After small delay compute after size and broadcast result
        try {
            Thread.sleep(800)
        } catch (_: Throwable) {}
        var afterSize = 0L
        try { afterSize = computeDirSize(File("/data/data/$pkg/cache")) } catch (_: Throwable) { afterSize = 0L }
        val freed = beforeSize - afterSize
        try {
            val out = Intent(ACTION_CLEAR_CACHE_RESULT).apply {
                putExtra(EXTRA_PKG, pkg)
                putExtra("beforeBytes", beforeSize)
                putExtra("afterBytes", afterSize)
                putExtra("freedBytes", freed)
            }
            sendBroadcast(out)
            Log.i("CacheAccessibilityService", "broadcasted clear result for $pkg freed=$freed")
        } catch (_: Throwable) {
        }
    }

    // Public wrapper so other classes in the process can trigger a clear without relying on broadcasts
    fun clearCacheForPackage(pkg: String) {
        Log.e("NOVA_AS", "clearCacheForPackage: direct call received for $pkg")
        executor.execute { performClearCacheForPackage(pkg) }
    }

    private fun computeDirSize(file: File?): Long {
        if (file == null || !file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        val children = file.listFiles() ?: return 0L
        for (c in children) {
            try { sum += computeDirSize(c) } catch (_: Throwable) {}
        }
        return sum
    }
}
