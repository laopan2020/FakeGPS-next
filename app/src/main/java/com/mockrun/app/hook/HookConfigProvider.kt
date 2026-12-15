package com.mockrun.app.hook

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import com.mockrun.app.util.Diag
import com.mockrun.app.util.HookChannel
import com.mockrun.app.util.HookChannelPrefs
import com.mockrun.app.util.logFailure
import kotlinx.coroutines.*

object HookStateBridge {
    private const val TAG = "HookState"

    @Volatile
    var isHookActive: Boolean = false
        private set

    @Volatile
    var latitude: Double = 39.9042
        private set

    @Volatile
    var longitude: Double = 116.4074
        private set

    @Volatile
    var altitude: Double = 50.0
        private set

    @Volatile
    var bearing: Float = 0f
        private set

    @Volatile
    var speed: Float = 0f
        private set

    @Volatile
    var updateTimestamp: Long = 0L
        private set

    /**
     * 最近一次写入时的 `SystemClock.elapsedRealtime()`。
     *
     * 钩子用它判断这份配置是否来自本次开机：进程被杀或重启之后，残留配置里的这个值要么过期，
     * 要么比当前开机时长还大，两种情况都会判为无效，从而停止伪造、让真实定位回来。
     */
    @Volatile
    var updateElapsed: Long = 0L
        private set

    @Volatile
    var lastSystemHookHeartbeat: Long = 0L
        private set

    @Volatile
    private var lastSuSyncTime: Long = 0L

    @Volatile
    private var lastSyncedActive: Boolean? = null

    /** 只有显式清理（clearPublishedState）才擦坐标，见该方法注释。 */
    @Volatile
    private var wipeCoordsOnNextInactive = false

    @Volatile
    var multiTargetRulesJson: String = ""
        private set

    fun setMultiTargetRules(json: String) {
        multiTargetRulesJson = json
    }

    @Volatile
    private var lastSensorPublishAt: Long = 0L

    /**
     * 把步频/步数/加速度发布给 LSPosed 目标应用侧。
     *
     * 目标应用进程里的 hook 通过 SystemProperties 读取；这是唯一不需要跨进程 Binder
     * 的通道。仅 Root 可用时发布，非 Root 保持 inactive。
     */
    fun publishSensorState(active: Boolean, steps: Long, cadence: Int, accelZ: Float) {
        val now = System.currentTimeMillis()
        if (active && now - lastSensorPublishAt < 700L) return
        lastSensorPublishAt = now
        asyncScope.launch {
            val cmd = buildString {
                append("setprop debug.fakegps.sensor_active ${if (active) 1 else 0}; ")
                append("setprop debug.fakegps.sensor_steps $steps; ")
                append("setprop debug.fakegps.sensor_cadence $cadence; ")
                append("setprop debug.fakegps.sensor_accel $accelZ; ")
                append("setprop debug.fakegps.sensor_time $now")
            }
            runSu(cmd)
        }
    }

    fun recordSystemHookHeartbeat() {
        lastSystemHookHeartbeat = System.currentTimeMillis()
    }

    /**
     * 执行 su 命令并**捕获 stdout**。
     *
     * RootSuBridge.executeCommand 只返回成败布尔值，无法拿到输出；
     * 环境指纹导出需要确认文件真的写成功（对比 `ls -l` 的输出）。
     *
     * 同步阻塞调用 —— 调用方必须在后台线程上执行。
     *
     * @return stdout 文本；su 不可用或执行失败返回 null
     */
    fun runSu(cmd: String): String? {
        var process: Process? = null
        return runCatching {
            // 不依赖 PATH：KernelSU 的 su 挂载在 /system/bin/su，
            // 但部分机型只在动态路径暴露，这里显式优先绝对路径。
            val suBin = listOf("/system/bin/su", "/system/xbin/su", "su")
                .firstOrNull { it == "su" || java.io.File(it).exists() } ?: "su"
            process = Runtime.getRuntime().exec(arrayOf(suBin, "-c", cmd))
            process.outputStream.close()
            val out = process.inputStream.bufferedReader().use { it.readText() }
            val err = process.errorStream.bufferedReader().use { it.readText() }
            val code = process.waitFor()
            if (code != 0) {
                Diag.w(TAG, "runSu exit=$code :: ${cmd.take(120)} :: $err")
                null
            } else {
                out
            }
        }.logFailure(TAG, "runSu :: ${cmd.take(120)}").getOrNull()
            .also { runCatching { process?.destroy() } }
    }

    fun isSystemHookAlive(): Boolean {
        return (System.currentTimeMillis() - lastSystemHookHeartbeat) < 60_000L
    }

    /**
     * 立刻清掉已发布的 hook 配置（SystemProperties / /data 文件 / Settings.Global）。
     *
     * 使用场景：用户切到 [com.mockrun.app.util.HookChannel.PROVIDER] 通道 ——
     * 此后没有消费者，残留必须当场消失，而不是等下一次模拟停止或重启。
     */
    fun clearPublishedState(context: Context) {
        // 显式清理（切到 Provider 通道 / 真正停止）才擦坐标；
        // 普通的 update(false) 只把 active 置 0，不动坐标 ——
        // 否则"发布 active=1 后又被某处 update(false)"会把坐标清空，
        // 表现为 hook 永远拿不到坐标（真机实测：active=0 且 lat/lon 为空）。
        wipeCoordsOnNextInactive = true
        // active 由 true 变 false，update() 里的节流条件 (stateChanged) 必然成立，不会被 250ms 窗口挡住。
        update(context, false)
    }

    @Volatile
    var isRouteSimulation: Boolean = false
        private set

    fun setRouteSimulationMode(isRoute: Boolean) =
        setMovingSimulation(isRoute, if (isRoute) movingTargetKey else null)

    /**
     * 「连续移动类模拟」的范围控制：路线巡航与悬浮摇杆都属于这一类
     * （单点驻留不属于——它应该让规则自己的静态坐标优先）。
     *
     * @param moving true = 正在路线/摇杆漫游
     * @param targetKey null/空 = 全局通用（所有被注入应用一起跟随）；
     *                  非空 = 只有这条分流规则（`包名_用户id`）跟随，其它应用保持
     *                  自己的规则点或真实位置。已添加的分流应用优先级高于全局。
     */
    @Volatile
    var isMovingSimulation: Boolean = false
        private set

    @Volatile
    var movingTargetKey: String? = null
        private set

    /**
     * 单个生效范围的实时坐标快照。
     *
     * [scope] 为空串表示全局范围；非空是规则键 `包名_用户id`。分流的路线/摇杆写自己的快照，
     * 目标进程里的 hook 只读「自己那条分流」的快照 —— 全局与分流因此可以同时跑，且分流优先。
     */
    data class ScopedFeed(
        val latitude: Double,
        val longitude: Double,
        val altitude: Double,
        val bearing: Float,
        val speed: Float,
        val timestamp: Long,
        val elapsed: Long,
        val moving: Boolean,
        val targetKey: String
    )

    /** key = 范围（空串 = 全局，非空 = 规则键）。 */
    private val scopeFeeds = java.util.concurrent.ConcurrentHashMap<String, ScopedFeed>()

    /**
     * 取某个范围的实时坐标。
     *
     * **只返回该范围自己的快照，绝不回落到全局**：分流应用命中自己的规则时必须用自己那条路线，
     * 拿不到就退回规则里的静态点 —— 这正是「分流优先级高于全局」的实现点。
     * 全局范围（空串）的快照由本对象的单值字段镜像而来（[update] 每次都会刷新）。
     */
    fun feedFor(scope: String): ScopedFeed? =
        if (scope.isEmpty()) globalFeedSnapshot() else scopeFeeds[scope]

    private fun globalFeedSnapshot(): ScopedFeed {
        val moving = isMovingSimulation && movingTargetKey.isNullOrEmpty()
        return ScopedFeed(
            latitude = latitude,
            longitude = longitude,
            altitude = altitude,
            bearing = bearing,
            speed = speed,
            timestamp = updateTimestamp,
            elapsed = updateElapsed,
            moving = moving,
            targetKey = movingTargetKey.orEmpty()
        )
    }

    /** Provider 侧的新鲜度门禁只读这一个值，见 [lastGlobalPublishAt] 注释。 */
    fun lastGlobalPublishAtForProvider(): Long = lastGlobalPublishAt

    fun clearScopeFeed(scope: String) {
        if (scope.isEmpty()) {
            scopeFeeds.remove("")
        } else {
            scopeFeeds.remove(scope)
        }
        publishScopedFeeds()
    }

    fun clearAllScopeFeeds() {
        scopeFeeds.clear()
        publishScopedFeeds()
    }

    /** 当前所有分流范围的快照（不含全局，全局走单值通道）。 */
    fun scopedFeedsJson(): String {
        // 只有全局镜像（空串键）时没有分流要发布：返回空串，调用方据此清掉旧文件。
        if (scopeFeeds.keys.none { it.isNotEmpty() }) return ""
        return runCatching {
            val root = com.google.gson.JsonObject()
            scopeFeeds.forEach { (scope, feed) ->
                if (scope.isEmpty()) return@forEach
                root.add(scope, com.google.gson.JsonObject().apply {
                    addProperty("lat", feed.latitude)
                    addProperty("lon", feed.longitude)
                    addProperty("alt", feed.altitude)
                    addProperty("bearing", feed.bearing)
                    addProperty("speed", feed.speed)
                    addProperty("time", feed.timestamp)
                    addProperty("elapsed", feed.elapsed)
                    addProperty("moving", feed.moving)
                })
            }
            root.toString()
        }.logFailure(TAG, "build scoped feeds json", Diag.Level.DEBUG).getOrDefault("")
    }

    /**
     * 把分流范围坐标发布到 root 通道（/data 文件 + Settings.Global）。
     *
     * LSPatch 走 ContentProvider 实时读取，不需要这里；Root/LSPosed 通道下目标进程内的 hook
     * 只能读这些文件/设置，所以每条分流路线每 tick 都要落一份。与 [update] 的 su 节流共用
     * 250ms 窗口，避免每 100ms 起一个 su 进程。
     */
    private fun publishScopedFeeds() {
        val ctx = appContextRef ?: return
        val json = scopedFeedsJson()
        val now = System.currentTimeMillis()
        if (now - lastScopedPublishAt < 250L && json.isNotEmpty()) return
        lastScopedPublishAt = now
        asyncScope.launch {
            runCatching {
                if (json.isEmpty()) {
                    android.provider.Settings.Global.putString(ctx.contentResolver, "fake_gps_scoped", "")
                } else {
                    android.provider.Settings.Global.putString(ctx.contentResolver, "fake_gps_scoped", json)
                }
            }.logFailure(TAG, "publish scoped feeds to Settings.Global", Diag.Level.DEBUG)
            val cmd = if (json.isEmpty()) {
                "rm -f /data/local/tmp/fake_gps_scoped.json /data/system/fake_gps_scoped.json 2>/dev/null"
            } else {
                "echo '$json' > /data/system/fake_gps_scoped.json 2>/dev/null; " +
                    "chmod 644 /data/system/fake_gps_scoped.json 2>/dev/null; " +
                    "echo '$json' > /data/local/tmp/fake_gps_scoped.json 2>/dev/null; " +
                    "chmod 644 /data/local/tmp/fake_gps_scoped.json 2>/dev/null; " +
                    "settings put global fake_gps_scoped '$json' 2>/dev/null"
            }
            runCatching {
                com.mockrun.app.core.location.RootSuBridge().executeCommand(cmd)
            }.logFailure(TAG, "publish scoped feeds via su", Diag.Level.DEBUG)
        }
    }

    @Volatile
    private var lastScopedPublishAt: Long = 0L

    /**
     * 全局范围最近一次真正发布坐标的时间。
     *
     * 不能只看 [isHookActive]：任何一条分流路线跑起来也会把它置 true，而全局通道里的坐标
     * 还是上一次全局模拟（甚至单点）留下的 —— 没做分流、也没开全局模拟的应用会读到一条
     * 早就过期的坐标。Provider 用它做 20s 新鲜度门禁，和 hook 侧对 timestamp 的判断同量级。
     */
    @Volatile
    private var lastGlobalPublishAt: Long = 0L

    /** 由 [update] 记录，供 [publishScopedFeeds] 在后台线程写 Settings.Global。 */
    @Volatile
    private var appContextRef: android.content.Context? = null

    fun setMovingSimulation(moving: Boolean, targetKey: String?) {
        val normalized = targetKey?.takeIf { it.isNotBlank() }
        val changed = isMovingSimulation != moving || movingTargetKey != normalized
        isMovingSimulation = moving
        movingTargetKey = normalized
        if (changed) publishMovingScopeProps(moving)
    }

    /**
     * 只对齐内存态（必要时才发布属性）。
     *
     * 摇杆每 tick 调用它做「自愈」：其它服务（单点/路线停止 → stopSelf → onDestroy）
     * 的清理是异步的，晚到的一次 setMovingSimulation(false, null) 会把用户刚选的
     * 分流范围覆盖成全局。每 tick 重新落一次内存态，就不怕这种晚到的清理。
     */
    fun ensureMovingSimulation(targetKey: String?) {
        val normalized = targetKey?.takeIf { it.isNotBlank() }
        val changed = !isMovingSimulation || movingTargetKey != normalized
        isMovingSimulation = true
        if (movingTargetKey != normalized) movingTargetKey = normalized
        if (changed) publishMovingScopeProps(true)
    }

    private fun publishMovingScopeProps(moving: Boolean) {
        asyncScope.launch {
            runCatching {
                com.mockrun.app.core.location.RootSuBridge().executeCommand(
                    "setprop debug.fakegps.is_route ${if (moving) "1" else "0"}; " +
                        "setprop debug.fakegps.moving_target ${movingTargetKey.orEmpty()}"
                )
            }.logFailure(TAG, "publish moving scope props", Diag.Level.DEBUG)
        }
    }

    // 串行化所有 su 发布：update(true)/update(false)/route 切换若并发执行，
    // 清坐标命令可能晚于新的 active 命令落地，最终状态与内存态相反。
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val asyncScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1) + kotlinx.coroutines.SupervisorJob()
    )

    fun update(
        context: Context?,
        active: Boolean,
        lat: Double = latitude,
        lon: Double = longitude,
        alt: Double = 50.0,
        bear: Float = 0f,
        spd: Float = 0f,
        scope: String = com.mockrun.app.core.location.SimulationScope.GLOBAL,
        moving: Boolean = false
    ) {
        // 溯源：真机上出现过"update(true) 之后又被某处 update(false) 清零"，
        // 导致 active=0 / time=0 而坐标还在 —— hook 于是永远判定过期、不接管。
        // 这条日志把调用者打出来，用来定位那个多余的 update(false)。
        runCatching {
            val c = Throwable().stackTrace.getOrNull(2)
            Diag.i(TAG, "update(active=$active) from ${c?.className?.substringAfterLast('.')}.${c?.methodName}")
        }
        isHookActive = active
        // 全局范围才镜像到单值字段：旧通道（setprop / Settings.Global fake_gps_config /
        // 系统 mock provider）只有一份坐标，分流范围不能把全局位置覆盖掉。
        val isGlobalScope = scope.isEmpty()
        if (isGlobalScope) {
            latitude = lat
            longitude = lon
            altitude = alt
            bearing = bear
            speed = spd
            if (active) lastGlobalPublishAt = System.currentTimeMillis()
        }
        updateTimestamp = System.currentTimeMillis()
        updateElapsed = android.os.SystemClock.elapsedRealtime()
        val elapsed = updateElapsed
        appContextRef = context ?: appContextRef
        if (active) {
            scopeFeeds[scope] = ScopedFeed(
                latitude = lat,
                longitude = lon,
                altitude = alt,
                bearing = bear,
                speed = spd,
                timestamp = updateTimestamp,
                elapsed = elapsed,
                moving = moving || (isGlobalScope && isMovingSimulation),
                targetKey = if (isGlobalScope) movingTargetKey.orEmpty() else scope
            )
        }
        if (!isGlobalScope) {
            // 分流范围：只写分流通道，不碰全局通道；发布完就可以返回了。
            if (active) publishScopedFeeds()
            return
        }

        context?.let { ctx ->
            // PROVIDER 通道没有任何消费者：不再往 setprop / /data 文件 / Settings.Global 发布坐标。
            // 这些位置对任何进程可读（getprop 全局可读），写了就是纯粹的坐标残留。
            // 注意：
            //  1) 内存态（HookStateBridge）仍然更新 —— 它只在本进程内被 getLocation 读取；
            //  2) **active=false 的清理路径必须放行**，否则「切到 Provider 时清残留」会被自己挡住。
            if (active && !com.mockrun.app.util.HookChannelPrefs.shouldPublishHookConfig(ctx)) {
                return@let
            }
            // LSPatch：配置只走内存态 → ContentProvider（getLiveLocation），
            // 目标应用进程直接 Binder 读取。这条路径**完全不需要 root**，
            // 所以要跳过下面所有 setprop / Settings.Global / su 发布：
            // 既没有消费者，又会在非 Root 机上每 250ms 白起一次 su 进程。
            if (com.mockrun.app.util.HookChannelPrefs.isLspatch(ctx)) {
                return@let
            }
            // 1. SharedPreferences update (Immediate)
            runCatching {
                val sp = ctx.getSharedPreferences("hook_config", Context.MODE_PRIVATE)
                val editor = sp.edit()
                    .putBoolean("is_active", active)
                    .putFloat("bearing", bear)
                    .putFloat("speed", spd)
                    .putLong("timestamp", updateTimestamp)
                    .putLong("elapsed", elapsed)
                if (active) {
                    editor.putString("latitude", lat.toString())
                        .putString("longitude", lon.toString())
                } else {
                    // inactive 不保留坐标：setprop/Settings.Global/私有 XML 都可能被读取。
                    editor.remove("latitude")
                        .remove("longitude")
                }
                editor.apply()

                val prefsFile = java.io.File(ctx.applicationInfo.dataDir, "shared_prefs/hook_config.xml")
                if (prefsFile.exists()) {
                    prefsFile.setReadable(true, false)
                }
            }.logFailure(TAG, "channel 1: write hook_config SharedPreferences", Diag.Level.DEBUG)

            val jsonStr =
                """{"isActive":$active,"latitude":$lat,"longitude":$lon,"altitude":$alt,"bearing":$bear,"speed":$spd,"time":$updateTimestamp,"elapsed":$elapsed}"""

            // 2. Settings.Global update (zero IPC overhead in system_server, readable by all apps)
            runCatching {
                if (active) {
                    android.provider.Settings.Global.putString(ctx.contentResolver, "fake_gps_config", jsonStr)
                } else {
                    android.provider.Settings.Global.putString(
                        ctx.contentResolver,
                        "fake_gps_config",
                        """{"isActive":false,"time":$updateTimestamp}"""
                    )
                }
            }.logFailure(TAG, "channel 2: write Settings.Global fake_gps_config", Diag.Level.DEBUG)

            // 3. Local file writes (cacheDir)
            runCatching {
                val cacheDir = ctx.cacheDir
                val tmpFile = java.io.File(cacheDir, "current_hook.json")
                if (active) {
                    tmpFile.writeText(
                        """{"active":$active,"lat":$lat,"lon":$lon,"alt":$alt,"bearing":$bear,"speed":$spd,"time":$updateTimestamp}"""
                    )
                    tmpFile.setReadable(true, false)
                } else {
                    if (tmpFile.exists()) {
                        tmpFile.delete()
                    }
                }
                Unit
            }.logFailure(TAG, "channel 3: write cacheDir/current_hook.json", Diag.Level.DEBUG)

            // 4. Multi-Channel System Sync via Root (Asynchronous, NEVER blocks UI thread)
            val now = System.currentTimeMillis()
            val stateChanged = (lastSyncedActive != active)
            // 节流窗口从 1200ms 收紧到 250ms：摇杆/路线模拟下位置每秒变多次，
            // 1.2s 的窗口会让 system_server 读到明显滞后的点。
            // su 有进程创建开销，250ms 已是实用下限。
            if (stateChanged || (now - lastSuSyncTime > 250L)) {
                lastSuSyncTime = now
                lastSyncedActive = active

                asyncScope.launch {
                    runCatching {
                        val activeInt = if (active) 1 else 0
                        val pkgDir = ctx.applicationInfo.dataDir
                        val suCmd = if (active) {
                            buildString {
                                append("setprop debug.fakegps.active $activeInt; ")
                                append("setprop debug.fakegps.time $updateTimestamp; ")
                                append("setprop debug.fakegps.elapsed $elapsed; ")
                                append("setprop debug.fakegps.lat $lat; ")
                                append("setprop debug.fakegps.lon $lon; ")
                                append("setprop debug.fakegps.alt $alt; ")
                                append("setprop debug.fakegps.bearing $bear; ")
                                append("setprop debug.fakegps.speed $spd; ")
                                append("echo '$jsonStr' > /data/system/fake_gps_hook.json 2>/dev/null; ")
                                // 0644 rather than 0666. The hook has to be able to READ these from
                                // any process, so world-readable is load-bearing — but world-WRITABLE
                                // is not. With 0666 any app on the device could rewrite the
                                // coordinates this hook serves.
                                append("chmod 644 /data/system/fake_gps_hook.json 2>/dev/null; ")
                                append("echo '$jsonStr' > /data/local/tmp/fake_gps_hook.json 2>/dev/null; ")
                                // /data/local/tmp 是 shell_data_file，system_server 可读 —— 这是
                                // Android 11+ 上唯一对 system_server 可靠的通道。
                                // XSharedPreferences 读 /data/data/<pkg>/shared_prefs 会被
                                // SELinux 拒绝（u:r:system_server:s0 读 app_data_file）。
                                append("chmod 644 /data/local/tmp/fake_gps_hook.json 2>/dev/null; ")
                                append("settings put global fake_gps_config '$jsonStr' 2>/dev/null; ")
                                // 只给 traverse 权限，不开放目录列举；文件才 0644。
                                append("chmod 711 $pkgDir 2>/dev/null; ")
                                append("chmod 771 $pkgDir/shared_prefs 2>/dev/null; ")
                                // Owner is this app (it is the one writing the prefs), so 0644 still
                                // lets it write while keeping other apps read-only.
                                append("chmod 644 $pkgDir/shared_prefs/hook_config.xml 2>/dev/null; ")
                                // 分流范围的坐标：同一个 su 进程里顺手写掉，避免每 tick 再起一个
                                val scoped = scopedFeedsJson()
                                if (scoped.isNotEmpty()) {
                                    append("echo '$scoped' > /data/system/fake_gps_scoped.json 2>/dev/null; ")
                                    append("chmod 644 /data/system/fake_gps_scoped.json 2>/dev/null; ")
                                    append("echo '$scoped' > /data/local/tmp/fake_gps_scoped.json 2>/dev/null; ")
                                    append("chmod 644 /data/local/tmp/fake_gps_scoped.json 2>/dev/null; ")
                                    append("settings put global fake_gps_scoped '$scoped' 2>/dev/null")
                                } else {
                                    append("rm -f /data/system/fake_gps_scoped.json /data/local/tmp/fake_gps_scoped.json 2>/dev/null")
                                }
                            }
                        } else {
                            buildString {
                                append("setprop debug.fakegps.active 0; ")
                                append("setprop debug.fakegps.time 0; ")
                                append("setprop debug.fakegps.elapsed 0; ")
                                // 坐标本身也必须清：`setprop` 的属性对任何进程可读，
                                // 只清 active 而把 lat/lon 留到重启，等于把"用户上次伪造到哪"一直挂在系统里。
                                if (wipeCoordsOnNextInactive) {
                                    append("setprop debug.fakegps.lat \"\" 2>/dev/null; ")
                                    append("setprop debug.fakegps.lon \"\" 2>/dev/null; ")
                                    append("setprop debug.fakegps.alt \"\" 2>/dev/null; ")
                                    append("setprop debug.fakegps.bearing \"\" 2>/dev/null; ")
                                    append("setprop debug.fakegps.speed \"\" 2>/dev/null; ")
                                    wipeCoordsOnNextInactive = false
                                }
                                append("setprop debug.fakegps.is_route 0 2>/dev/null; ")
                                append("rm -f /data/system/fake_gps_hook.json 2>/dev/null; ")
                                append("rm -f /data/local/tmp/fake_gps_hook.json 2>/dev/null; ")
                                append("settings delete global fake_gps_config 2>/dev/null; ")
                                append("settings put secure location_mode 3 2>/dev/null; ")
                                append("settings put global wifi_scan_always_enabled 1 2>/dev/null; ")
                                append("settings put global ble_scan_always_enabled 1 2>/dev/null; ")
                                append("settings put global assisted_gps_enabled 1 2>/dev/null")
                            }
                        }
                        var process: Process? = null
                        try {
                            process = Runtime.getRuntime().exec(arrayOf("su", "-c", suCmd))
                            process.outputStream.close()
                            process.waitFor()
                        } finally {
                            // Best-effort resource cleanup — deliberately not logged, same
                            // reasoning as RootSuBridge: failures here are harmless.
                            runCatching { process?.inputStream?.close() }
                            runCatching { process?.errorStream?.close() }
                            runCatching { process?.destroy() }
                        }
                    }.logFailure(
                        TAG,
                        "root sync of hook state (SystemProperties + /data files + Settings.Global) — " +
                            "hook will fall back to the non-root channels"
                    )
                }
            }
        }
    }
}

class HookConfigProvider : ContentProvider() {

    private companion object {
        const val TAG = "HookProvider"
    }

    override fun onCreate(): Boolean = true

    /**
     * Gate every inbound call on the caller's uid.
     *
     * ## Why not a permission
     *
     * This provider is deliberately `exported` because the hook runs inside `system_server`,
     * which cannot hold an app-signature permission — a `protectionLevel="signature"` guard
     * would lock the framework out of its own config channel.
     *
     * ## Why uid gating
     *
     * Before this check **any installed app** could call `getLocation` on
     * `content://com.mockrun.app.hook.provider` and read the current spoofed coordinates plus
     * the hook-active flag. That leaks the user's spoofed position and reveals that this app is
     * installed and active.
     *
     * Allowed callers: this app itself, the system uid, root and shell. Everything else is
     * refused and recorded.
     *
     * ## Accepted trade-off
     *
     * The hook's ContentProvider channels (used as a fallback in `loadMultiTargetRules()` and
     * `getGlobalActiveLocation()`) stop working when the hook runs inside a third-party app
     * process, because that process's uid is not on the list. Those channels are already
     * last-resort — SystemProperties, the `/data/system` and `/data/local/tmp` files,
     * `Settings.Global` and XSharedPreferences are all tried first — and a refusal is now
     * logged instead of passing silently. If this turns out to matter on a real device, the
     * fix is to have the app push state into XSharedPreferences rather than relaxing this check.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // 分流规则**不**走 uid 门禁。
        //
        // 规则内容（包名 + 用户自己选的坐标）本来就已经通过三条通道暴露给任何进程：
        // 0644 的 hook_config.xml、0644 的 /data/local/tmp/fake_gps_multitarget.json、
        // 以及 Settings.Global —— 在这里加门禁保护不了任何东西，却会让 hook 在**目标应用进程**里
        // 的 ContentProvider 通道必然失效（该 uid 不在白名单里），于是"必须把应用也加进 LSPosed
        // 作用域才能生效"。真正敏感的是实时伪造坐标（getLocation），那一个仍然门禁。
        if (method == "getMultiTargetRules") {
            val fullJson = readMultiTargetRulesJson()
            // system_server/root/shell/self 需要全量；普通目标应用只应看到自己的规则。
            // 否则任意无权限应用都能枚举用户在伪造哪些应用以及精确坐标。
            val visibleJson = if (isTrustedCaller()) {
                fullJson
            } else {
                val uid = Binder.getCallingUid()
                val packages = runCatching {
                    context?.packageManager?.getPackagesForUid(uid)?.toSet().orEmpty()
                }.getOrDefault(emptySet())
                // Android UID 布局：userId * 100000 + appId；工作资料 uid 也能正确归户。
                filterMultiTargetRules(fullJson, packages, uid / 100_000)
            }
            return Bundle().apply { putString("json", visibleJson) }
        }
        // LSPatch 的实时坐标通道。
        //
        // 为什么必须单独一个方法、且**不能**直接放开 getLocation：
        // LSPatch 把本模块嵌进目标应用，目标进程的 uid 不在可信名单里，getLocation 必然被
        // 拒绝；而路线模拟 / 悬浮摇杆每秒要下发多次移动坐标，只能靠 Binder 实时问。
        // 为了不把「用户正在伪造到哪」泄露给任意应用，这里按调用方 uid 做**自身规则**校验：
        // 只有用户在当前分流里为该包名建过启用中的规则，才返回数据。
        if (method == "getLiveLocation") {
            // arg = 生效范围：空前缀/空 = 全局；非空 = 该分流自己的实时坐标。
            return liveLocationForCaller(arg.orEmpty())
        }
        if (!isTrustedCaller()) {
            Diag.w(TAG, "refused call '$method' from untrusted uid ${Binder.getCallingUid()}")
            return null
        }
        return when (method) {
            "getLocation" -> {
                HookStateBridge.recordSystemHookHeartbeat()
                Bundle().apply {
                    putBoolean("is_active", HookStateBridge.isHookActive)
                    putDouble("latitude", HookStateBridge.latitude)
                    putDouble("longitude", HookStateBridge.longitude)
                    putDouble("altitude", HookStateBridge.altitude)
                    putFloat("bearing", HookStateBridge.bearing)
                    putFloat("speed", HookStateBridge.speed)
                    putLong("timestamp", HookStateBridge.updateTimestamp)
                }
            }
            "pingSystemServer" -> {
                HookStateBridge.recordSystemHookHeartbeat()
                Bundle().apply {
                    putBoolean("ack", true)
                }
            }
            "getMultiTargetRules" -> {
                // 保留分支：上面的提前返回已经处理，这里只为可读性留一个显式出口。
                Bundle().apply {
                    putString("json", readMultiTargetRulesJson())
                }
            }
            "isHookActive" -> {
                Bundle().apply {
                    val lspatchPublishing = runCatching { context }
                        .getOrNull()
                        ?.let { ctx ->
                            HookChannelPrefs.get(ctx) == HookChannel.LSPATCH &&
                                HookStateBridge.isHookActive
                        }
                        ?: false
                    putBoolean(
                        "is_active",
                        lspatchPublishing ||
                            HookStateBridge.isSystemHookAlive() || XposedStatusHelper.isModuleActive()
                    )
                }
            }
            "ping" -> {
                Bundle().apply {
                    putBoolean("available", true)
                    putString("version", com.mockrun.app.BuildConfig.VERSION_NAME)
                }
            }
            else -> null
        }
    }

    /**
     * 读分流规则 JSON，按「内存 → 主副本 → XSharedPreferences 兼容副本 → 缓存文件」顺序回落。
     *
     * 为什么不能只读内存：`HookStateBridge.multiTargetRulesJson` 是由 Hilt 单例
     * `MultiTargetRepository` 在构造时灌进去的，而 ContentProvider 可能在任何组件之前被调用
     * （system_server 或目标应用进程的第一次查询）。旧实现只回内存态，于是**模块应用重启之后**，
     * provider 会回答空字符串，system_server 侧读不到规则 → per-app 分流静默退化成真实定位。
     * 这里直接从磁盘副本读，重启不再丢规则。
     */
    private fun readMultiTargetRulesJson(): String {
        val inMemory = HookStateBridge.multiTargetRulesJson
        if (inMemory.isNotEmpty()) return inMemory

        val ctx = runCatching { context }.getOrNull()
        if (ctx == null) {
            Diag.w(TAG, "getMultiTargetRules: no provider context — rules channel degraded")
            return ""
        }

        val fromPrefs = runCatching {
            ctx.getSharedPreferences("multi_target_prefs", Context.MODE_PRIVATE)
                .getString("key_rules_json", null)
        }.logFailure(TAG, "read rules from multi_target_prefs", Diag.Level.DEBUG).getOrNull()
        if (!fromPrefs.isNullOrEmpty()) return fromPrefs

        val fromHookPrefs = runCatching {
            ctx.getSharedPreferences("hook_config", Context.MODE_PRIVATE)
                .getString("multitarget_rules_json", null)
        }.logFailure(TAG, "read rules from hook_config", Diag.Level.DEBUG).getOrNull()
        if (!fromHookPrefs.isNullOrEmpty()) return fromHookPrefs

        val fromCache = runCatching {
            val f = java.io.File(ctx.cacheDir, "multitarget_rules.json")
            if (f.exists() && f.canRead()) f.readText() else null
        }.logFailure(TAG, "read rules from cacheDir copy", Diag.Level.DEBUG).getOrNull()
        return fromCache.orEmpty()
    }

    /**
     * LSPatch 实时坐标通道。
     *
     * 返回的是**应用进程内存里的当前模拟点**（路线 / 摇杆每 tick 都会刷新），
     * 目标应用进程内的 hook 通过 `getLiveLocation` 逐次拉取，因此移动轨迹与摇杆漫游
     * 在没有 root、没有 system_server 改写的情况下同样生效。
     *
     * 访问控制（不放开 [getLocation] 的原因见 [call] 的注释）：
     * - 可信调用方（本应用 / system / root / shell）：直接放行；
     * - 其它进程：只允许在 **LSPatch 通道**下访问，并且
     *   · 分流规则为空（用户没做逐应用分流，等价于全局模拟），或
     *   · 调用方包名在分流里有启用中的规则。
     *   这样既能让被注入的目标应用拿到数据，又不会让任意应用读取用户正在伪造到哪里。
     */
    private fun liveLocationForCaller(scope: String): Bundle? {
        val ctx = runCatching { context }.getOrNull() ?: return null
        val trusted = isTrustedCaller()
        if (!trusted) {
            if (!HookChannelPrefs.isLspatch(ctx)) {
                Diag.w(TAG, "getLiveLocation refused: channel is not LSPATCH")
                return null
            }
            val uid = Binder.getCallingUid()
            val packages = runCatching {
                ctx.packageManager.getPackagesForUid(uid)?.toSet().orEmpty()
            }.getOrDefault(emptySet())
            if (!canCallerReadLive(packages, uid / 100_000, readMultiTargetRulesJson())) {
                Diag.w(TAG, "getLiveLocation refused for uid $uid: no enabled rule")
                return null
            }
        }
        // 分流范围：只回该范围自己的快照。没有就返回 null —— 调用方（hook）会退回规则静态点，
        // **不能**拿全局坐标顶替，否则「分流优先级高于全局」立刻失效。
        // 全局范围仍然允许非 moving 的快照：那是单点驻留，LSPatch 下就靠它生效。
        val feed = HookStateBridge.feedFor(scope) ?: return null
        if (scope.isEmpty()) {
            if (!HookStateBridge.isHookActive) return null
            // 全局通道只认 20s 内真正发布过的坐标：分流路线在跑时不能把上一次全局点当成本次的。
            if (System.currentTimeMillis() - HookStateBridge.lastGlobalPublishAtForProvider() > 20_000L) return null
        } else if (!feed.moving) {
            return null
        }
        if (feed.latitude == 0.0 && feed.longitude == 0.0) return null
        return Bundle().apply {
            putBoolean("is_active", true)
            putDouble("latitude", feed.latitude)
            putDouble("longitude", feed.longitude)
            putDouble("altitude", feed.altitude)
            putFloat("bearing", feed.bearing)
            putFloat("speed", feed.speed)
            putLong("timestamp", feed.timestamp)
            // elapsed 是跨进程判断「本次开机是否有效」的唯一依据，必须一起下发。
            putLong("elapsed", feed.elapsed)
            // is_moving：单点驻留为 false（规则自带坐标优先），路线/摇杆为 true。
            putBoolean("is_moving", feed.moving)
            putString("moving_target", feed.targetKey)
        }
    }

    /**
     * 调用方能否读取实时坐标。语义（用户可见的优先级）：
     *
     * 1. 没有任何分流规则 → **全局通用**，所有被注入应用一起跟随；
     * 2. 有分流规则时 → **已添加的应用优先于全局**：
     *    · 命中自己的规则：启用且非「透传真实位置」才给数据（暂停/透传必须拿不到，
     *      否则「排除某应用」形同虚设）；
     *    · 没有命中自己的规则：回退全局通用，而不是一律拒绝
     *      （旧实现「有规则就只认规则」导致 LSPatch 下全局定位完全失效）。
     */
    internal fun canCallerReadLive(packages: Set<String>, userId: Int, json: String): Boolean {
        if (packages.isEmpty()) return false
        if (json.isBlank()) return true
        val array = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull() ?: return true
        if (array.size() == 0) return true
        for (element in array) {
            val obj = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val pkg = runCatching { obj.get("packageName")?.asString }.getOrNull() ?: continue
            val ruleUser = runCatching { obj.get("userId")?.asInt ?: 0 }.getOrDefault(0)
            if (pkg !in packages || ruleUser != userId) continue
            // 命中自己的规则：暂停 = 不参与分流 → 回退全局，所以仍然允许读取；
            // 只有显式「透传真实位置」才拒绝（那是用户主动排除该应用）。
            val mode = runCatching { obj.get("mode")?.asString ?: "STATIONARY" }.getOrDefault("STATIONARY")
            return mode != "REAL_PASSTHROUGH"
        }
        // 没有落在自己头上的规则 → 回退全局通用。
        return true
    }

    /** See [call] for why gating happens here rather than via a manifest permission. */
    private fun isTrustedCaller(): Boolean {
        val uid = Binder.getCallingUid()
        // Fully qualified on purpose: this file also uses java.lang.Process for `su` execution,
        // so importing android.os.Process here would shadow it and break those call sites.
        return uid == android.os.Process.myUid() ||
            uid == android.os.Process.SYSTEM_UID ||
            uid == android.os.Process.ROOT_UID ||
            uid == android.os.Process.SHELL_UID
    }

    /**
     * 只保留调用方自己的分流规则。纯函数，便于单测；JSON 损坏时返回空数组，
     * 不把整包规则泄露给普通应用。
     */
    internal fun filterMultiTargetRules(json: String, packages: Set<String>, userId: Int): String {
        if (json.isBlank() || packages.isEmpty()) return "[]"
        val array = runCatching { JsonParser.parseString(json).asJsonArray }.getOrNull() ?: return "[]"
        val out = JsonArray()
        for (element in array) {
            val obj = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val pkg = runCatching { obj.get("packageName")?.asString }.getOrNull()
            val ruleUser = runCatching { obj.get("userId")?.asInt ?: 0 }.getOrDefault(0)
            if (pkg in packages && ruleUser == userId) out.add(obj)
        }
        return out.toString()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
