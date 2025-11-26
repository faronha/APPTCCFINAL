package com.pulseX.com.optimizer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import android.app.ActivityManager
import android.os.StatFs
import android.os.Environment
import android.view.accessibility.AccessibilityManager
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.bridge.Arguments
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class AutoOptimizerService : Service() {
  companion object {
    const val TAG = "AutoOptimizerService"
    const val CHANNEL_ID = "nova_optimizer_channel"
    const val ACTION_START = "com.pulseX.com.optimizer.ACTION_START"
    const val ACTION_RUN_NOW = "com.pulseX.com.optimizer.ACTION_RUN_NOW"
    const val ACTION_STOP = "com.pulseX.com.optimizer.ACTION_STOP"
  }

  private val scheduler = ScheduledThreadPoolExecutor(1)
  private var future: ScheduledFuture<*>? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
    Log.i(TAG, "service created")
    try {
      val prefs = applicationContext.getSharedPreferences("nova_optimizer", Context.MODE_PRIVATE)
      prefs.edit().putBoolean("running", true).apply()
      Log.i(TAG, "service flag set running=true")
    } catch (t: Throwable) {
      Log.w(TAG, "onCreate: failed to write running flag: ${t.message}")
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action
    if (action == ACTION_STOP) {
      stopSelf()
      return START_NOT_STICKY
    }

    if (action == ACTION_RUN_NOW) {
      // Run one-off optimization cycle synchronously on scheduler
      scheduler.execute {
        try {
          executeOptimizationCycle()
        } catch (t: Throwable) {
          Log.w(TAG, "executeOptimizationCycle failed: ${t.message}")
        }
      }
      return START_NOT_STICKY
    }

    startForeground(1, buildNotification("Auto optimizer running"))

    // schedule periodic job every 5 minutes by default
    val periodMs = intent?.getLongExtra("periodMs", 5 * 60 * 1000L) ?: 5 * 60 * 1000L
    future?.cancel(true)
    future = scheduler.scheduleAtFixedRate(Runnable {
      try {
        executeOptimizationCycle()
      } catch (t: Throwable) {
        Log.w(TAG, "executeOptimizationCycle failed: ${t.message}")
      }
    }, 0, periodMs, TimeUnit.MILLISECONDS)

    return START_STICKY
  }

  private fun executeOptimizationCycle() {
    try {
      Log.i(TAG, "executeOptimizationCycle: start")

      // 1) Memory info (BEFORE)
      val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val memInfoBefore = ActivityManager.MemoryInfo()
      am.getMemoryInfo(memInfoBefore)
      val availMemBefore = memInfoBefore.availMem
      val totalMem = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) memInfoBefore.totalMem else -1L

      // 2) Storage info (BEFORE)
      val statBefore = StatFs(Environment.getDataDirectory().path)
      val freeBytesBefore = statBefore.availableBytes
      val totalBytes = statBefore.blockCountLong * statBefore.blockSizeLong

      // 3) Find candidate apps by accessible cache size
      val pm = packageManager
      val apps = pm.getInstalledApplications(0) ?: emptyList()
      val candidates = mutableListOf<Pair<String, Long>>()
      for (app in apps) {
        try {
          if ((app.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue
          val pkg = app.packageName
          val cacheDir = File(applicationContext.dataDir, "app_${pkg}_cache").takeIf { false } // placeholder to avoid lint
          val actualCache = File("/data/data/$pkg/cache")
          val size = computeDirSizeLocal(actualCache)
          if (size > 0L) candidates.add(Pair(pkg, size))
        } catch (t: Throwable) {
          Log.w(TAG, "candidate scan error: ${t.message}")
        }
      }

      candidates.sortByDescending { it.second }
      val top = candidates.take(6)

      // 4) Accessibility available?
      val amgr = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
      val accessibilityEnabled = amgr.isEnabled

      // Build a JS-friendly list of targets
      val targetsMap = Arguments.createArray()
      for ((pkg, size) in top) {
        val m = Arguments.createMap()
        m.putString("packageName", pkg)
        m.putDouble("cacheBytes", size.toDouble())
        targetsMap.pushMap(m)
      }

      // 5) Attempt clears for top packages
      var totalFreedByAccessibility = 0L
      if (accessibilityEnabled) {
        for ((pkg, _) in top) {
          try {
            val intent = Intent(CacheAccessibilityService.ACTION_CLEAR_CACHE).apply { putExtra(CacheAccessibilityService.EXTRA_PKG, pkg) }
            sendBroadcast(intent)
            Log.i(TAG, "broadcasted clear cache for $pkg")
            Thread.sleep(300)
          } catch (t: Throwable) {
            Log.w(TAG, "broadcast send failed for $pkg: ${t.message}")
          }
        }
      } else {
        Log.i(TAG, "Accessibility disabled — will perform own-app cleanup and emit warning")
      }

      // 6) Clear own app cache and files (best-effort)
      var ownFreed = 0L
      try {
        val cacheDir = applicationContext.cacheDir
        ownFreed += deleteDirContents(cacheDir)
        val filesDir = applicationContext.filesDir
        ownFreed += deleteDirContents(filesDir)
        // additional dirs
        val externalCache = applicationContext.externalCacheDir
        ownFreed += deleteDirContents(externalCache)
      } catch (t: Throwable) {
        Log.w(TAG, "own cleanup failed: ${t.message}")
      }

      // 7) Clear WebView data on main thread
      try {
        Handler(Looper.getMainLooper()).post {
          try {
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            Log.i(TAG, "WebView data cleared")
          } catch (t: Throwable) {
            Log.w(TAG, "WebView clear failed: ${t.message}")
          }
        }
      } catch (t: Throwable) {
        Log.w(TAG, "scheduling WebView clear failed: ${t.message}")
      }

      // 8) Request GC / light trim
      try {
        Runtime.getRuntime().gc()
      } catch (_: Throwable) {}

      // small sleep to let GC / accessibility automation take effect
      try { Thread.sleep(400) } catch (_: Throwable) {}

      // 9) Recompute AFTER memory/storage
      val memInfoAfter = ActivityManager.MemoryInfo()
      am.getMemoryInfo(memInfoAfter)
      val availMemAfter = memInfoAfter.availMem

      val statAfter = StatFs(Environment.getDataDirectory().path)
      val freeBytesAfter = statAfter.availableBytes

      // 10) Emit event to JS with summary (include before/after)
      try {
        val reactCtx = (application as? ReactApplicationContextProvider)?.getReactApplicationContext()
        if (reactCtx != null) {
          val map = Arguments.createMap()
          map.putDouble("availMemBefore", availMemBefore.toDouble())
          map.putDouble("availMemAfter", availMemAfter.toDouble())
          map.putDouble("totalMem", totalMem.toDouble())
          map.putDouble("freeStorageBefore", freeBytesBefore.toDouble())
          map.putDouble("freeStorageAfter", freeBytesAfter.toDouble())
          map.putDouble("totalStorageBytes", totalBytes.toDouble())
          map.putBoolean("accessibilityEnabled", accessibilityEnabled)
          map.putDouble("ownFreedBytes", ownFreed.toDouble())
          map.putArray("targets", targetsMap)
          map.putDouble("timestamp", System.currentTimeMillis().toDouble())
          reactCtx.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
            .emit("AndroidOptimizerAction", map)
        } else {
          Log.w(TAG, "React context not available — cannot emit JS event")
        }
      } catch (t: Throwable) {
        Log.w(TAG, "emit to JS failed: ${t.message}")
      }

      Log.i(TAG, "executeOptimizationCycle: done — targets=${top.size} ownFreed=$ownFreed")

    } catch (t: Throwable) {
      Log.w(TAG, "executeOptimizationCycle outer error: ${t.message}")
    }
  }

  private fun computeDirSizeLocal(file: File?): Long {
    if (file == null || !file.exists()) return 0L
    if (file.isFile) return file.length()
    var sum = 0L
    val children = file.listFiles() ?: return 0L
    for (c in children) {
      try { sum += computeDirSizeLocal(c) } catch (_: Throwable) { }
    }
    return sum
  }

  private fun deleteDirContents(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var freed = 0L
    val children = dir.listFiles() ?: return 0L
    for (c in children) {
      try {
        if (c.isDirectory) {
          freed += deleteDirContents(c)
          if (c.delete()) freed += 0L
        } else {
          val len = c.length()
          if (c.delete()) freed += len
        }
      } catch (e: Throwable) {
        Log.e(TAG, "deleteDirContents: failed to delete ${c.path}: ${e.message}")
      }
    }
    return freed
  }

  override fun onDestroy() {
    try {
      val prefs = applicationContext.getSharedPreferences("nova_optimizer", Context.MODE_PRIVATE)
      prefs.edit().putBoolean("running", false).apply()
      Log.i(TAG, "service flag set running=false")
    } catch (t: Throwable) {
      Log.w(TAG, "onDestroy: failed to write running flag: ${t.message}")
    }
    future?.cancel(true)
    scheduler.shutdownNow()
    Log.i(TAG, "service destroyed")
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? {
    return null
  }

  private fun buildNotification(text: String): Notification {
    val intent = packageManager.getLaunchIntentForPackage(packageName)
    val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setContentTitle("Nova Optimizer")
      .setContentText(text)
      .setSmallIcon(android.R.drawable.ic_menu_manage)
      .setContentIntent(pending)
      .setOngoing(true)
      .build()
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val channel = NotificationChannel(CHANNEL_ID, "Nova Optimizer", NotificationManager.IMPORTANCE_LOW)
      nm.createNotificationChannel(channel)
    }
  }
}

// Helper interface to obtain React context when service runs inside same process
interface ReactApplicationContextProvider {
  fun getReactApplicationContext(): com.facebook.react.bridge.ReactApplicationContext
}
