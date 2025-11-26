package com.pulseX.com.optimizer

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.Settings
import android.content.ComponentName
import android.util.Log
import android.webkit.WebStorage
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.os.Debug
import android.content.ComponentCallbacks2
import android.os.Environment
import android.os.StatFs
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import androidx.annotation.RequiresApi
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import java.io.File
import java.util.concurrent.TimeUnit
import com.facebook.react.modules.core.DeviceEventManagerModule

class AndroidOptimizerModule(
  reactContext: ReactApplicationContext
) : ReactContextBaseJavaModule(reactContext) {

  private val cacheExecutor = Executors.newSingleThreadExecutor()
  // Executor for periodic metrics streaming to JS
  private val metricsExecutor: ScheduledExecutorService = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
  @Volatile
  private var metricsFuture: ScheduledFuture<*>? = null
  // CPU snapshot state for delta-based cpu% calculation
  private val cpuSnapshotLock = Any()
  private var lastTotalJiffies: Long = 0L
  private val lastPidJiffies: MutableMap<Int, Long> = mutableMapOf()
  private var lastCpuSnapshotTime: Long = 0L
  init {
    try {
      val isDebuggable = (reactApplicationContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
      if (isDebuggable) {
        // Auto-start metrics in debug builds so devs don't need to press START_METRICS
        metricsFuture = metricsExecutor.scheduleAtFixedRate(Runnable {
          try { emitMetrics() } catch (_: Throwable) { }
        }, 0, 1000, TimeUnit.MILLISECONDS)
        Log.i("Optimizer", "AndroidOptimizerModule: auto-started metrics (debug)")
      }
    } catch (t: Throwable) {
      Log.w("Optimizer", "auto-start metrics failed: ${t.message}")
    }
    // Register receiver to pick up AccessibilityService results and forward to JS
    try {
      val filter = IntentFilter()
      filter.addAction(CacheAccessibilityService.ACTION_CLEAR_CACHE_RESULT)
      reactApplicationContext.registerReceiver(object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
          try {
            if (intent == null) return
            if (intent.action == CacheAccessibilityService.ACTION_CLEAR_CACHE_RESULT) {
              val pkg = intent.getStringExtra(CacheAccessibilityService.EXTRA_PKG) ?: ""
              val before = intent.getLongExtra("beforeBytes", 0L)
              val after = intent.getLongExtra("afterBytes", 0L)
              val freed = intent.getLongExtra("freedBytes", 0L)
              val map = Arguments.createMap()
              map.putString("packageName", pkg)
              map.putDouble("beforeBytes", before.toDouble())
              map.putDouble("afterBytes", after.toDouble())
              map.putDouble("freedBytes", freed.toDouble())
              reactApplicationContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit("AndroidOptimizerAction", map)
            }
          } catch (_: Throwable) {}
        }
      }, filter)
    } catch (_: Throwable) {}
  }
  private fun computeDirSize(file: File?): Long {
    if (file == null || !file.exists()) return 0L
    if (file.isFile) return file.length()
    var sum = 0L
    val children = file.listFiles() ?: return 0L
    for (c in children) {
      try {
        sum += computeDirSize(c)
      } catch (e: Throwable) {
        Log.e("OptimizerCache", "computeDirSize: error traversing ${c.path}: ${e.message}")
      }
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
        Log.e("OptimizerCache", "deleteDirContents: failed to delete ${c.path}: ${e.message}")
      }
    }
    return freed
  }

  override fun getName() = "AndroidOptimizer"

  @ReactMethod
  fun getAppCacheSize(packageName: String, promise: Promise) {
    cacheExecutor.execute {
      try {
        val cacheDir = File("/data/data/$packageName/cache")
        val size = computeDirSize(cacheDir)
        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        // Use double to transport 64-bit values safely to JS
        map.putDouble("cacheBytes", size.toDouble())
        promise.resolve(map)
      } catch (t: Throwable) {
        Log.e("OptimizerCache", "getAppCacheSize failed for $packageName: ${t.message}", t)
        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("cacheBytes", 0.0)
        promise.resolve(map)
      }
    }
  }

  @ReactMethod
  fun scanAppCache(packageName: String, promise: Promise) {
    cacheExecutor.execute {
      try {
        val cacheDir = File("/data/data/$packageName/cache")
        val size = computeDirSize(cacheDir)
        var fileCount = 0L
        try {
          fun countFiles(f: File?): Long {
            if (f == null || !f.exists()) return 0L
            if (f.isFile) return 1L
            var cnt = 0L
            val children = f.listFiles() ?: return 0L
            for (c in children) {
              try { cnt += countFiles(c) } catch (_: Throwable) { }
            }
            return cnt
          }
          fileCount = countFiles(cacheDir)
        } catch (e: Throwable) {
          Log.w("OptimizerCache", "scanAppCache: countFiles failed: ${e.message}")
        }

        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("cacheBytes", size.toDouble())
        map.putDouble("fileCount", fileCount.toDouble())
        promise.resolve(map)
      } catch (t: Throwable) {
        Log.e("OptimizerCache", "scanAppCache failed for $packageName: ${t.message}", t)
        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("cacheBytes", 0.0)
        map.putDouble("fileCount", 0.0)
        promise.resolve(map)
      }
    }
  }

  @ReactMethod
  fun getAppStorageStats(packageName: String, promise: Promise) {
    cacheExecutor.execute {
      try {
        var cacheBytes = 0L
        var dataBytes = 0L
        var appBytes = 0L
        var source = "filesystem"

        try {
          val pm = reactApplicationContext.packageManager
          val ai = pm.getApplicationInfo(packageName, 0)
          // compute filesystem sizes as fallback / primary method
          val dataDir = File(ai.dataDir ?: "/data")
          val fsData = computeDirSize(dataDir)
          val cacheDir = File(ai.dataDir + "/cache")
          val fsCache = computeDirSize(cacheDir)
          val apkFile = File(ai.publicSourceDir ?: "")
          val apkSize = if (apkFile.exists()) apkFile.length() else 0L

          cacheBytes = fsCache
          dataBytes = fsData
          appBytes = fsData + apkSize
          source = "filesystem"
        } catch (e: Throwable) {
          Log.w("OptimizerCache", "getAppStorageStats: filesystem fallback failed: ${e.message}")
        }

        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("cacheBytes", cacheBytes.toDouble())
        map.putDouble("dataBytes", dataBytes.toDouble())
        map.putDouble("appBytes", appBytes.toDouble())
        map.putString("source", source)
        promise.resolve(map)
      } catch (t: Throwable) {
        Log.e("OptimizerCache", "getAppStorageStats failed for $packageName: ${t.message}", t)
        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("cacheBytes", 0.0)
        map.putDouble("dataBytes", 0.0)
        map.putDouble("appBytes", 0.0)
        map.putString("source", "error")
        promise.resolve(map)
      }
    }
  }

  @ReactMethod
  fun clearCache(packageName: String, promise: Promise) {
    cacheExecutor.execute {
      try {
        val cacheDir = File("/data/data/$packageName/cache")
        val before = computeDirSize(cacheDir)

        var privilegedAttempt = false
        // Try privileged DevicePolicyManager clear if available (Device Owner)
        try {
          val dpm = reactApplicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
          val isOwner = try { dpm.isDeviceOwnerApp(reactApplicationContext.packageName) } catch (_: Throwable) { false }
          if (isOwner) {
            privilegedAttempt = true
            try {
              val adminComponent = ComponentName(reactApplicationContext, NovaDeviceAdminReceiver::class.java)
              val exec = Executors.newSingleThreadExecutor()
              dpm.clearApplicationUserData(adminComponent, packageName, exec, object : DevicePolicyManager.OnClearApplicationUserDataListener {
                override fun onApplicationUserDataCleared(pkg: String?, succeeded: Boolean) {
                  Log.i("OptimizerCache", "clearCache: DevicePolicyManager cleared data for $pkg succeeded=$succeeded")
                }
              })
              Log.i("OptimizerCache", "clearCache: privileged DevicePolicyManager.clearApplicationUserData invoked for $packageName")
            } catch (e: Throwable) {
              Log.e("OptimizerCache", "clearCache: privileged DPM attempt failed: ${e.message}", e)
            }
          }
        } catch (e: Throwable) {
          Log.w("OptimizerCache", "clearCache: DPM check failed: ${e.message}")
        }

        // Try PackageManager.deleteApplicationCacheFiles via reflection (best-effort)
        try {
          val pm = reactApplicationContext.packageManager
          try {
            val method = pm.javaClass.getMethod("deleteApplicationCacheFiles", String::class.java, Class.forName("android.content.pm.IPackageDataObserver"))
            // Call with null observer is not permitted; call reflectively with proxy stub if available — skip detailed callback handling
            method.invoke(pm, packageName, null)
            Log.i("OptimizerCache", "clearCache: attempted PackageManager.deleteApplicationCacheFiles via reflection for $packageName")
            privilegedAttempt = true
          } catch (e: NoSuchMethodException) {
            Log.w("OptimizerCache", "clearCache: PackageManager.deleteApplicationCacheFiles not available: ${e.message}")
          }
        } catch (e: Throwable) {
          Log.w("OptimizerCache", "clearCache: reflection call to deleteApplicationCacheFiles failed: ${e.message}")
        }

        // If privileged attempts above did not remove files, perform manual deletion
        Log.i("OptimizerCache", "clearCache: Fallback: manual cache deletion triggered for $packageName")
        val freed = deleteDirContents(cacheDir)

        // Recompute after
        val after = computeDirSize(cacheDir)
        val freedBytes = before - after

        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("beforeBytes", before.toDouble())
        map.putDouble("afterBytes", after.toDouble())
        map.putDouble("freedBytes", freedBytes.toDouble())
        promise.resolve(map)
      } catch (t: Throwable) {
        Log.e("OptimizerCache", "clearCache failed for $packageName: ${t.message}", t)
        val map = Arguments.createMap()
        map.putString("packageName", packageName)
        map.putDouble("beforeBytes", 0.0)
        map.putDouble("afterBytes", 0.0)
        map.putDouble("freedBytes", 0.0)
        promise.resolve(map)
      }
    }
  }

  @ReactMethod
  fun clearAllCache(promise: Promise) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      promise.reject(
        "UNSUPPORTED",
        "Android 6.0+ bloqueia a limpeza geral de cache por apps. Abra as configurações de armazenamento."
      )
      openStorageSettings()
      return
    }
    try {
      val activityManager =
        reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      @Suppress("DEPRECATION")
      val cleared = activityManager.clearApplicationUserData()
      promise.resolve(cleared)
    } catch (t: Throwable) {
      promise.reject("CLEAR_ALL_CACHE_FAILED", t)
    }
  }

  @ReactMethod
  fun clearAppCache(packageName: String, promise: Promise) {
    // Prefer privileged Device Owner API when available
    try {
      val dpm = reactApplicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
      val isOwner = dpm.isDeviceOwnerApp(reactApplicationContext.packageName)
      if (isOwner && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        val adminComponent = ComponentName(reactApplicationContext, NovaDeviceAdminReceiver::class.java)
        val executor = Executors.newSingleThreadExecutor()
        dpm.clearApplicationUserData(adminComponent, packageName, executor, object : DevicePolicyManager.OnClearApplicationUserDataListener {
          override fun onApplicationUserDataCleared(pkg: String?, succeeded: Boolean) {
            try {
              promise.resolve(succeeded)
            } catch (e: Throwable) {
            }
          }
        })
        return
      }
    } catch (t: Throwable) {
      // ignore and fallback to accessibility approach
    }

    // Fallback: try to automate via AccessibilityService if enabled.
    try {
      val component = ComponentName(
        reactApplicationContext,
        "com.pulseX.com.optimizer.CacheAccessibilityService"
      )
      val flat = component.flattenToString()
      val enabled = Settings.Secure.getString(
        reactApplicationContext.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
      )

      if (enabled != null && enabled.contains(flat, ignoreCase = true)) {
        // Prefer direct invocation when the AccessibilityService instance is available
        val svc = CacheAccessibilityService.instance
        if (svc != null) {
          try {
            Log.e("NOVA_AS", "AndroidOptimizerModule: direct call to CacheAccessibilityService for $packageName")
            svc.clearCacheForPackage(packageName)
            promise.resolve(true)
            return
          } catch (t: Throwable) {
            Log.w("NOVA_AS", "direct call failed: ${t.message}")
          }
        }

        // Fallback: send broadcast to accessibility service to perform UI automation
        val intent = Intent(CacheAccessibilityService.ACTION_CLEAR_CACHE).apply {
          putExtra(CacheAccessibilityService.EXTRA_PKG, packageName)
        }
        reactApplicationContext.sendBroadcast(intent)
        promise.resolve(true)
        return
      } else {
        // Accessibility not enabled — fallback to best-effort manual deletion of the app cache
        try {
          val cacheDir = File("/data/data/$packageName/cache")
          val before = computeDirSize(cacheDir)
          val freed = deleteDirContents(cacheDir)
          val after = computeDirSize(cacheDir)
          val map = Arguments.createMap()
          map.putString("packageName", packageName)
          map.putDouble("beforeBytes", before.toDouble())
          map.putDouble("afterBytes", after.toDouble())
          map.putDouble("freedBytes", freed.toDouble())
          promise.resolve(map)
          return
        } catch (e: Throwable) {
          Log.w("OptimizerCache", "clearAppCache fallback manual deletion failed: ${e.message}")
          // As a last resort, open the App Settings so user can clear manually
          try {
            openAppSettings(packageName)
          } catch (_: Throwable) {}
          promise.reject(
            "ACCESSIBILITY_REQUIRED",
            "Accessibility service not enabled and manual deletion failed. Por favor, limpe o cache manualmente nas configurações."
          )
          return
        }
      }
    } catch (t: Throwable) {
      // Fallback: open app settings so the user can clear cache manually
      try {
        openAppSettings(packageName)
        promise.resolve(true)
      } catch (e: Throwable) {
        promise.reject("CLEAR_APP_CACHE_FAILED", e)
      }
    }
  }

  @ReactMethod
  fun killBackgroundApps(promise: Promise) {
    val activityManager =
      reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.FROYO) {
        activityManager.killBackgroundProcesses(reactApplicationContext.packageName)
      } else {
        @Suppress("DEPRECATION")
        activityManager.restartPackage(reactApplicationContext.packageName)
      }
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("KILL_BG_FAILED", t)
    }
  }

  @ReactMethod
  fun trimMemory(level: Int, promise: Promise) {
    try {
      // Use getCurrentActivity() to obtain the Activity instance
      getCurrentActivity()?.onTrimMemory(level)
      Runtime.getRuntime().gc()
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("TRIM_MEMORY_FAILED", t)
    }
  }

  @ReactMethod
  fun getHeavyApps(thresholdMb: Double, promise: Promise) {
    try {
      val usageStatsManager =
        reactApplicationContext.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
      val end = System.currentTimeMillis()
      val start = end - TimeUnit.HOURS.toMillis(6)
      val stats =
        usageStatsManager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
          ?: emptyList()

      val array = Arguments.createArray()
      stats.forEach { stat ->
        val pkg = stat.packageName
        val size = getAppSizeMb(pkg)
        if (size >= thresholdMb) {
          val map = Arguments.createMap().apply {
            putString("packageName", pkg)
            putDouble("sizeMb", size)
            putDouble("foregroundMinutes", stat.totalTimeInForeground / 60000.0)
          }
          array.pushMap(map)
        }
      }
      promise.resolve(array)
    } catch (t: Throwable) {
      promise.reject("HEAVY_APPS_FAILED", t)
    }
  }

  @ReactMethod
  fun getSystemStats(promise: Promise) {
    try {
      val activityManager = reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val memInfo = ActivityManager.MemoryInfo()
      activityManager.getMemoryInfo(memInfo)

      val totalRam = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
        memInfo.totalMem.toDouble() / (1024 * 1024 * 1024)
      } else {
        // fallback: estimate by available
        (memInfo.availMem + 0L).toDouble() / (1024 * 1024 * 1024)
      }

      val availRam = memInfo.availMem.toDouble() / (1024 * 1024 * 1024)

      val stat = StatFs(Environment.getDataDirectory().path)
      val blockSize = stat.blockSizeLong
      val totalBlocks = stat.blockCountLong
      val availBlocks = stat.availableBlocksLong
      val totalStorage = (totalBlocks * blockSize).toDouble() / (1024 * 1024 * 1024)
      val freeStorage = (availBlocks * blockSize).toDouble() / (1024 * 1024 * 1024)

      // Round numerically to avoid locale-dependent formatting (e.g., "7,23" in pt-BR)
      fun round2(v: Double): Double {
        return Math.round(v * 100.0) / 100.0
      }

      val map = Arguments.createMap()
      map.putDouble("totalRamGb", round2(totalRam))
      map.putDouble("availRamGb", round2(availRam))
      map.putDouble("totalStorageGb", round2(totalStorage))
      map.putDouble("freeStorageGb", round2(freeStorage))

      promise.resolve(map)
    } catch (t: Throwable) {
      promise.reject("GET_STATS_FAILED", t)
    }
  }

  @ReactMethod
  fun killHeavyProcesses(thresholdMb: Double, promise: Promise) {
    try {
      val activityManager = reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val running = activityManager.runningAppProcesses ?: emptyList()
      val resultArray = Arguments.createArray()

      for (proc in running) {
        val pkgList = proc.pkgList ?: continue
        // consider background processes as candidates
        if (proc.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_BACKGROUND) {
          for (pkg in pkgList) {
            try {
              if (pkg == reactApplicationContext.packageName) continue
              // avoid system apps
              val ai = reactApplicationContext.packageManager.getApplicationInfo(pkg, 0)
              if ((ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
              activityManager.killBackgroundProcesses(pkg)
              val map = Arguments.createMap()
              map.putString("packageName", pkg)
              map.putDouble("memoryMb", 0.0)
              map.putBoolean("killed", true)
              resultArray.pushMap(map)
            } catch (e: Throwable) {
              val map = Arguments.createMap()
              map.putString("packageName", pkg)
              map.putDouble("memoryMb", 0.0)
              map.putBoolean("killed", false)
              resultArray.pushMap(map)
            }
          }
        }
      }

      promise.resolve(resultArray)
    } catch (t: Throwable) {
      promise.reject("KILL_HEAVY_FAILED", t)
    }
  }

  @ReactMethod
  fun openUsageAccessSettings() {
    val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    reactApplicationContext.startActivity(intent)
  }

  @ReactMethod
  fun openAccessibilitySettings() {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    reactApplicationContext.startActivity(intent)
  }

  @ReactMethod
  fun openAssistant() {
    try {
      val intent = Intent(Intent.ACTION_ASSIST).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      reactApplicationContext.startActivity(intent)
    } catch (t: Throwable) {
      try {
        // Fallback: open voice input settings or general settings
        val fallback = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        reactApplicationContext.startActivity(fallback)
      } catch (_: Throwable) {
        // final fallback: open general settings
        val gen = Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        reactApplicationContext.startActivity(gen)
      }
    }
  }

  @ReactMethod
  fun startAutoOptimize(packages: ReadableArray?, promise: Promise) {
    try {
      val pkgs = mutableListOf<String>()
      if (packages != null) {
        for (i in 0 until packages.size()) {
          val p = packages.getString(i)
          if (p != null) pkgs.add(p)
        }
      }

      // Check whether our AccessibilityService is enabled
      val component = ComponentName(
        reactApplicationContext,
        CacheAccessibilityService::class.java
      )
      val flat = component.flattenToString()
      val enabled = Settings.Secure.getString(
        reactApplicationContext.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
      )

      val accessibilityEnabled = enabled != null && enabled.contains(flat, ignoreCase = true)

      if (!accessibilityEnabled) {
        // Accessibility service not enabled -> instruct user and open settings
        val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        reactApplicationContext.startActivity(i)
        promise.reject(
          "ACCESSIBILITY_REQUIRED",
          "Accessibility service not enabled. Ative o serviço de acessibilidade 'Nova Optimizer' ou execute:\nadb shell settings put secure enabled_accessibility_services $flat\nadb shell settings put secure accessibility_enabled 1"
        )
        return
      }

      // If enabled, send broadcast to the AccessibilityService to clear cache for each package
      for (pkg in pkgs) {
        try {
          val intent = Intent(CacheAccessibilityService.ACTION_CLEAR_CACHE).apply {
            putExtra(CacheAccessibilityService.EXTRA_PKG, pkg)
          }
          reactApplicationContext.sendBroadcast(intent)
          Thread.sleep(300) // small spacing
        } catch (ignored: Throwable) {
        }
      }

      // As a best-effort: try to kill background processes for the packages
      try {
        val activityManager =
          reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (pkg in pkgs) {
          try {
            activityManager.killBackgroundProcesses(pkg)
          } catch (e: Throwable) {
          }
        }
      } catch (ignored: Throwable) {
      }


  @ReactMethod
  fun fullOptimize(promise: Promise) {
    try {
      val intent = Intent(reactApplicationContext, AutoOptimizerService::class.java).apply { action = AutoOptimizerService.ACTION_RUN_NOW }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        reactApplicationContext.startForegroundService(intent)
      } else {
        reactApplicationContext.startService(intent)
      }
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("FULL_OPT_FAILED", t)
    }
  }
      // Trigger a GC/trim request
      try {
        getCurrentActivity()?.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_MODERATE)
        Runtime.getRuntime().gc()
      } catch (ignored: Throwable) {
      }

      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("AUTO_OPTIMIZE_FAILED", t)
    }
  }

  @ReactMethod
  fun isAccessibilityEnabled(promise: Promise) {
    try {
      val component = ComponentName(
        reactApplicationContext,
        CacheAccessibilityService::class.java
      )
      val flat = component.flattenToString()
      val enabled = Settings.Secure.getString(
        reactApplicationContext.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
      )
      val accessibilityEnabled = enabled != null && enabled.contains(flat, ignoreCase = true)
      promise.resolve(accessibilityEnabled)
    } catch (t: Throwable) {
      promise.reject("IS_ACCESSIBILITY_FAILED", t)
    }
  }

  private fun openAppSettings(packageName: String) {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
      data = Uri.parse("package:$packageName")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    reactApplicationContext.startActivity(intent)
  }

  private fun openStorageSettings() {
    val intent = Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).apply {
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    reactApplicationContext.startActivity(intent)
  }

  // Read aggregated jiffies from /proc/stat first line (cpu)
  private fun readTotalJiffies(): Long {
    try {
      val statFile = File("/proc/stat")
      if (!statFile.exists()) return 0L
      val content = statFile.readText()
      val first = content.lines().firstOrNull() ?: return 0L
      if (!first.startsWith("cpu")) return 0L
      val parts = first.split(Regex("\\s+")).drop(1)
      var sum = 0L
      for (p in parts) {
        sum += p.toLongOrNull() ?: 0L
      }
      return sum
    } catch (_: Throwable) {
      return 0L
    }
  }

  // Read utime+stime for a pid from /proc/<pid>/stat (best-effort)
  private fun readPidJiffies(pid: Int): Long {
    try {
      val statFile = File("/proc/$pid/stat")
      if (!statFile.exists()) return 0L
      val content = statFile.readText()
      val idx = content.indexOf(')')
      if (idx >= 0) {
        val tail = content.substring(idx + 2)
        val parts = tail.split(Regex("\\s+"))
        if (parts.size > 13) {
          val utime = parts[11].toLongOrNull() ?: 0L
          val stime = parts[12].toLongOrNull() ?: 0L
          return utime + stime
        }
      }
    } catch (_: Throwable) {
    }
    return 0L
  }

  private fun getAppSizeMb(pkg: String): Double {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      getAppSizePostO(pkg)
    } else {
      getAppSizePreO(pkg)
    }
  }

  @RequiresApi(Build.VERSION_CODES.O)
  private fun getAppSizePostO(pkg: String): Double {
    // Some StorageStatsManager APIs may be restricted on certain devices/JDKs.
    // Fallback to computing a conservative estimate by summing APK and data directory sizes.
    val appInfo = reactApplicationContext.packageManager.getApplicationInfo(pkg, 0)
    val apkFile = File(appInfo.publicSourceDir ?: return 0.0)

    fun dirSize(file: File?): Long {
      if (file == null || !file.exists()) return 0L
      if (file.isFile) return file.length()
      var sum = 0L
      file.listFiles()?.forEach { sum += dirSize(it) }
      return sum
    }

    val apkSize = apkFile.length()
    val dataDir = File(appInfo.dataDir ?: "")
    val dataSize = dirSize(dataDir)
    return (apkSize + dataSize).toDouble() / (1024 * 1024)
  }

  private fun getAppSizePreO(pkg: String): Double {
    val info =
      reactApplicationContext.packageManager.getApplicationInfo(pkg, 0)
    val apk = File(info.publicSourceDir ?: return 0.0)
    return apk.length().toDouble() / (1024 * 1024)
  }

  @ReactMethod
  fun startMetricsStreaming(intervalMs: Int, promise: Promise) {
    try {
      val period = if (intervalMs <= 0) 1000L else intervalMs.toLong()
      // If already running, replace the schedule
      metricsFuture?.cancel(true)
      metricsFuture = metricsExecutor.scheduleAtFixedRate(Runnable {
        try {
          emitMetrics()
        } catch (_: Throwable) {
        }
      }, 0, period, TimeUnit.MILLISECONDS)
      Log.i("Optimizer", "startMetricsStreaming: started with periodMs=$period")
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("START_METRICS_FAILED", t)
    }
  }

  @ReactMethod
  fun startBackgroundOptimizer(periodMs: Int, promise: Promise) {
    try {
      val intent = Intent(reactApplicationContext, AutoOptimizerService::class.java).apply {
        putExtra("periodMs", if (periodMs <= 0) 5 * 60 * 1000L else periodMs.toLong())
        action = AutoOptimizerService.ACTION_START
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        reactApplicationContext.startForegroundService(intent)
      } else {
        reactApplicationContext.startService(intent)
      }
      // Request battery optimization exemption screen if not already ignored (best-effort)
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          val pm = reactApplicationContext.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
          val pkg = reactApplicationContext.packageName
          val ignoring = try { pm.isIgnoringBatteryOptimizations(pkg) } catch (_: Throwable) { false }
          if (!ignoring) {
            val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
              addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
              data = Uri.parse("package:$pkg")
            }
            try {
              reactApplicationContext.startActivity(i)
            } catch (_: Throwable) {
            }
          }
        }
      } catch (t: Throwable) {
        Log.w("Optimizer", "request battery exemption failed: ${t.message}")
      }
      Log.i("Optimizer", "startBackgroundOptimizer: service requested (periodMs=$periodMs)")
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("START_BG_FAILED", t)
    }
  }

  @ReactMethod
  fun stopBackgroundOptimizer(promise: Promise) {
    try {
      val intent = Intent(reactApplicationContext, AutoOptimizerService::class.java).apply { action = AutoOptimizerService.ACTION_STOP }
      reactApplicationContext.startService(intent)
      Log.i("Optimizer", "stopBackgroundOptimizer: stop requested")
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("STOP_BG_FAILED", t)
    }
  }

  @ReactMethod
  fun isBackgroundOptimizerRunning(promise: Promise) {
    try {
      val am = reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val running = try {
        val services = am.getRunningServices(Int.MAX_VALUE)
        val svcName = AutoOptimizerService::class.java.name
        var found = false
        for (s in services) {
          try {
            if (s.service.className == svcName) { found = true; break }
          } catch (_: Throwable) {}
        }
        found
      } catch (_: Throwable) {
        false
      }
      if (!running) {
        // fallback to SharedPreferences flag written by the service
        try {
          val prefs = reactApplicationContext.getSharedPreferences("nova_optimizer", Context.MODE_PRIVATE)
          val flag = prefs.getBoolean("running", false)
          promise.resolve(flag)
          return
        } catch (_: Throwable) {
        }
      }
      promise.resolve(running)
    } catch (t: Throwable) {
      promise.reject("IS_RUNNING_FAILED", t)
    }
  }

  @ReactMethod
  fun runShellCommand(cmd: String, promise: Promise) {
    try {
      val isDebuggable = (reactApplicationContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
      if (!isDebuggable) {
        promise.reject("NOT_ALLOWED", "runShellCommand is allowed only in debuggable builds")
        return
      }

      // whitelist simple allowed commands/prefixes to reduce risk
      val allowed = listOf(
        "ls",
        "df",
        "ps",
        "top -n 1",
        "cat /proc/meminfo",
        "pm list packages",
        "dumpsys meminfo",
        "getprop"
      )

      var matched = false
      for (a in allowed) {
        if (cmd == a || cmd.startsWith(a + " ") || cmd.startsWith(a)) { matched = true; break }
      }
      if (!matched) {
        promise.reject("NOT_ALLOWED_CMD", "Command not in whitelist")
        return
      }

      val pb = ProcessBuilder("sh", "-c", cmd)
      pb.redirectErrorStream(true)
      val proc = pb.start()
      val out = proc.inputStream.bufferedReader().use { it.readText() }
      val rc = proc.waitFor()
      val map = Arguments.createMap()
      map.putString("cmd", cmd)
      map.putString("stdout", out)
      map.putInt("exitCode", rc)
      promise.resolve(map)
    } catch (t: Throwable) {
      promise.reject("RUN_FAILED", t)
    }
  }

  @ReactMethod
  fun stopMetricsStreaming(promise: Promise) {
    try {
      metricsFuture?.cancel(true)
      metricsFuture = null
      Log.i("Optimizer", "stopMetricsStreaming: stopped")
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("STOP_METRICS_FAILED", t)
    }
  }

  private fun emitMetrics() {
    try {
      val activityManager = reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val memInfo = ActivityManager.MemoryInfo()
      activityManager.getMemoryInfo(memInfo)

      val totalRam = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
        memInfo.totalMem.toDouble() / (1024 * 1024 * 1024)
      } else {
        (memInfo.availMem + 0L).toDouble() / (1024 * 1024 * 1024)
      }

      val availRam = memInfo.availMem.toDouble() / (1024 * 1024 * 1024)

      val stat = StatFs(Environment.getDataDirectory().path)
      val blockSize = stat.blockSizeLong
      val totalBlocks = stat.blockCountLong
      val availBlocks = stat.availableBlocksLong
      val totalStorage = (totalBlocks * blockSize).toDouble() / (1024 * 1024 * 1024)
      val freeStorage = (availBlocks * blockSize).toDouble() / (1024 * 1024 * 1024)

      fun round2(v: Double): Double {
        return Math.round(v * 100.0) / 100.0
      }

      val map = Arguments.createMap()
      map.putDouble("totalRamGb", round2(totalRam))
      map.putDouble("availRamGb", round2(availRam))
      map.putDouble("totalStorageGb", round2(totalStorage))
      map.putDouble("freeStorageGb", round2(freeStorage))

      // Also include process memory info for this app and top processes
      try {
        val pid = android.os.Process.myPid()
        val pinfo = activityManager.getProcessMemoryInfo(intArrayOf(pid))
        if (pinfo != null && pinfo.isNotEmpty()) {
          val mi = pinfo[0]
          map.putDouble("nativePssKb", mi.nativePss.toDouble())
          map.putDouble("dalvikPssKb", mi.dalvikPss.toDouble())
          map.putDouble("totalPssKb", mi.totalPss.toDouble())
        }
      } catch (_: Throwable) {
      }

      // Top processes snapshot (best-effort): include PSS, oom_score, fdCount, cpu jiffies and delta-based cpu%
      try {
        val running = activityManager.runningAppProcesses ?: emptyList<ActivityManager.RunningAppProcessInfo>()
        // Read total jiffies for system snapshot
        val currentTotal = try { readTotalJiffies() } catch (_: Throwable) { 0L }
        val nowTs = System.currentTimeMillis()
        val procArray = Arguments.createArray()
        // If ActivityManager returns no running processes (restricted OEMs), fallback to scanning /proc
        val useProcFallback = running.isEmpty()
        if (useProcFallback) {
          try {
            val procRoot = File("/proc")
            val files = procRoot.listFiles() ?: emptyArray()
            var counted = 0
            for (f in files) {
              try {
                if (!f.isDirectory) continue
                val name = f.name
                if (!name.all { it.isDigit() }) continue
                val pid = name.toIntOrNull() ?: continue
                // limit to avoid heavy IO
                if (counted >= 80) break

                // process name
                var pkg = "unknown"
                try {
                  val cmd = File("/proc/$pid/cmdline")
                  if (cmd.exists()) {
                    val raw = cmd.readText().trim()
                    if (raw.isNotEmpty()) pkg = raw.split(Regex("\\s+"))[0]
                  }
                } catch (_: Throwable) { }

                // pss via ActivityManager (best-effort)
                var pss = 0
                try {
                  val memInfos = activityManager.getProcessMemoryInfo(intArrayOf(pid))
                  if (memInfos != null && memInfos.isNotEmpty()) pss = memInfos[0].totalPss
                } catch (_: Throwable) { }

                var oom = 0
                try { val oomFile = File("/proc/$pid/oom_score"); if (oomFile.exists()) oom = oomFile.readText().trim().toIntOrNull() ?: 0 } catch (_: Throwable) {}
                var fdCount = 0
                try { val fdDir = File("/proc/$pid/fd"); fdCount = fdDir.listFiles()?.size ?: 0 } catch (_: Throwable) {}
                var cpuJiffies = 0L
                try { cpuJiffies = readPidJiffies(pid) } catch (_: Throwable) {}

                val pm = Arguments.createMap()
                pm.putString("packageName", pkg)
                pm.putDouble("pid", pid.toDouble())
                pm.putDouble("pssKb", pss.toDouble())
                pm.putDouble("oomScore", oom.toDouble())
                pm.putDouble("fdCount", fdCount.toDouble())
                pm.putDouble("cpuJiffies", cpuJiffies.toDouble())
                pm.putDouble("cpuPercent", 0.0)
                pm.putString("importance", "proc")
                pm.putBoolean("cached", false)
                    procArray.pushMap(pm)
                    counted += 1
                  } catch (_: Throwable) { }
                }
              } catch (_: Throwable) { }
            } else {
              for (proc in running) {
          try {
            val pid = proc.pid
            val pkg = (proc.pkgList ?: emptyArray()).firstOrNull() ?: proc.processName ?: "unknown"

            val memInfos = activityManager.getProcessMemoryInfo(intArrayOf(pid))
            val pss = if (memInfos != null && memInfos.isNotEmpty()) memInfos[0].totalPss else 0

            // oom_score
            var oom = 0
            try {
              val oomFile = File("/proc/$pid/oom_score")
              if (oomFile.exists()) {
                oom = oomFile.readText().trim().toIntOrNull() ?: 0
              }
            } catch (_: Throwable) { }

            // fd count
            var fdCount = 0
            try {
              val fdDir = File("/proc/$pid/fd")
              fdCount = fdDir.listFiles()?.size ?: 0
            } catch (_: Throwable) { }

            // cpu jiffies (utime + stime) from /proc/<pid>/stat (best-effort)
            var cpuJiffies = 0L
            var cpuPercent = 0.0
            try {
              val pidJ = readPidJiffies(pid)
              cpuJiffies = pidJ
              // compute delta-based cpu percent using last snapshot
              synchronized(cpuSnapshotLock) {
                val deltaTotal = if (lastTotalJiffies > 0L) (currentTotal - lastTotalJiffies) else 0L
                val lastPid = lastPidJiffies[pid] ?: 0L
                val deltaPid = if (pidJ - lastPid > 0L) (pidJ - lastPid) else 0L
                if (deltaTotal > 0L) {
                  cpuPercent = (deltaPid.toDouble() * 100.0) / deltaTotal.toDouble()
                }
                // update temp map; we'll persist after loop
              }
            } catch (_: Throwable) { }

            val pm = Arguments.createMap()
            pm.putString("packageName", pkg)
            pm.putDouble("pid", pid.toDouble())
            pm.putDouble("pssKb", pss.toDouble())
            pm.putDouble("oomScore", oom.toDouble())
            pm.putDouble("fdCount", fdCount.toDouble())
            pm.putDouble("cpuJiffies", cpuJiffies.toDouble())
            pm.putDouble("cpuPercent", cpuPercent)
            pm.putString("importance", proc.importance.toString())
            pm.putBoolean("cached", proc.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)
            procArray.pushMap(pm)
          } catch (_: Throwable) { }
          }
        }
        // persist the cpu snapshot for next emission
        try {
          synchronized(cpuSnapshotLock) {
            lastTotalJiffies = currentTotal
            lastCpuSnapshotTime = nowTs
            // rebuild lastPidJiffies from current running list
            try {
              lastPidJiffies.clear()
              for (proc in running) {
                try {
                  val pid = proc.pid
                  val pidJ = readPidJiffies(pid)
                  lastPidJiffies[pid] = pidJ
                } catch (_: Throwable) { }
              }
            } catch (_: Throwable) { }
          }
        } catch (_: Throwable) { }
        map.putArray("topProcesses", procArray)
        try {
          Log.i("Optimizer", "emitMetrics: useProcFallback=$useProcFallback procCount=${procArray.size()}")
        } catch (_: Throwable) {}
        try {
          // Log a compact summary for visibility in logcat
          var maxPss = 0L
          var maxPkg = ""
          for (i in 0 until procArray.size()) {
            try {
              val item = procArray.getMap(i) ?: continue
              val pss = try { item.getDouble("pssKb").toLong() } catch (_: Throwable) { 0L }
              if (pss > maxPss) {
                maxPss = pss
                maxPkg = try { item.getString("packageName") ?: "" } catch (_: Throwable) { "" }
              }
            } catch (_: Throwable) { }
          }
          Log.i("Optimizer", "emitMetrics summary: topCount=${procArray.size()} maxPssKb=$maxPss topPkg=$maxPkg")
        } catch (_: Throwable) {}
      } catch (_: Throwable) { }

      reactApplicationContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
        .emit("AndroidOptimizerMetrics", map)
      Log.i("Optimizer", "emitMetrics: emitted metrics payload")
    } catch (t: Throwable) {
      Log.w("OptimizerCache", "emitMetrics failed: ${t.message}")
    }
  }

  private fun emitAction(eventType: String, payload: com.facebook.react.bridge.ReadableMap?) {
    try {
      val map = Arguments.createMap()
      map.putString("type", eventType)
      if (payload != null) {
        map.putMap("payload", payload)
      }
      reactApplicationContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
        .emit("AndroidOptimizerAction", map)
    } catch (t: Throwable) {
      Log.w("Optimizer", "emitAction failed: ${t.message}")
    }
  }

  @ReactMethod
  fun clearWebViewData(promise: Promise) {
    try {
      try {
        WebStorage.getInstance().deleteAllData()
      } catch (_: Throwable) {}
      try {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null as ValueCallback<Boolean>?)
        cm.flush()
      } catch (_: Throwable) {}
      Log.i("Optimizer", "clearWebViewData: cleared WebView storage and cookies")
      promise.resolve(true)
    } catch (t: Throwable) {
      promise.reject("CLEAR_WEBVIEW_FAILED", t)
    }
  }

  @ReactMethod
  fun performSmartOptimize(packages: ReadableArray?, promise: Promise) {
    cacheExecutor.execute {
      try {
        val pkgs = mutableListOf<String>()
        if (packages != null) {
          for (i in 0 until packages.size()) {
            packages.getString(i)?.let { pkgs.add(it) }
          }
        }

        val activityManager = reactApplicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (pkg in pkgs) {
          try {
            val cacheDir = File("/data/data/$pkg/cache")
            val before = computeDirSize(cacheDir)
            val freed = deleteDirContents(cacheDir)
            val after = computeDirSize(cacheDir)

            // Attempt to kill background processes for the package
            try { activityManager.killBackgroundProcesses(pkg) } catch (_: Throwable) {}

            val msg = "pkg=$pkg before=$before after=$after freed=$freed"
            Log.i("Optimizer", "smart_opt: $msg")

            // Emit structured action event to JS
            val payload = Arguments.createMap().apply {
              putString("packageName", pkg)
              putDouble("beforeBytes", before.toDouble())
              putDouble("afterBytes", after.toDouble())
              putDouble("freedBytes", freed.toDouble())
              putString("reason", "smart_opt")
            }
            reactApplicationContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
              .emit("AndroidOptimizerAction", payload)
          } catch (e: Throwable) {
            Log.w("Optimizer", "performSmartOptimize: failed for $pkg: ${e.message}")
          }
        }
        promise.resolve(true)
      } catch (t: Throwable) {
        promise.reject("SMART_OPTIMIZE_FAILED", t)
      }
    }
  }
}




