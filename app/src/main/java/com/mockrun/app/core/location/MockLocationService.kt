package com.mockrun.app.core.location

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.mockrun.app.MainActivity
import com.mockrun.app.R
import com.google.gson.Gson
import com.mockrun.app.domain.model.Route
import com.mockrun.app.domain.model.RouteMode
import com.mockrun.app.domain.model.SimulatedPoint
import com.mockrun.app.util.Diag
import com.mockrun.app.util.HookChannelPrefs
import com.mockrun.app.util.logFailure
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.math.abs

/**
 * Foreground Service responsible for injecting mock GPS coordinates into the Android OS.
 *
 * Requirements:
 * 1. User must have set this app as the "Mock location app" in Developer Options.
 * 2. Manifest must declare FOREGROUND_SERVICE and FOREGROUND_SERVICE_LOCATION (Android 14+).
 * 3. Holds a PARTIAL_WAKE_LOCK to prevent CPU sleep during background simulation.
 *
 * ## 多范围并行
 *
 * 每条路线都属于一个「生效范围」：全局（[SimulationScope.GLOBAL]）或某一条应用分流
 * （`包名_用户id`）。同一个服务里可以同时跑多条路线 —— 每个范围一个独立循环、独立进度、
 * 独立启停/暂停/调速，互不影响；只有**同一个范围**内的再次启动会替换掉原来那条。
 *
 * 坐标发布也按范围分流：全局路线写系统级通道（setprop / Settings.Global / 系统 mock provider），
 * 分流路线只写该分流自己的通道，由目标应用进程内的 hook 读取 —— 这样分流的优先级天然高于全局，
 * 又不会把别的应用一起带走。
 */
@AndroidEntryPoint
class MockLocationService : Service() {

    companion object {
        const val CHANNEL_ID = "mock_location_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.mockrun.app.ACTION_START"
        const val ACTION_PAUSE = "com.mockrun.app.ACTION_PAUSE"
        const val ACTION_RESUME = "com.mockrun.app.ACTION_RESUME"
        const val ACTION_STOP = "com.mockrun.app.ACTION_STOP"
        const val ACTION_SET_SPEED = "com.mockrun.app.ACTION_SET_SPEED"
        /** 旧接口：按进度 0..1 定位。保留只为向后兼容，新代码用 [ACTION_SEEK_DISTANCE]。 */
        const val ACTION_SEEK = "com.mockrun.app.ACTION_SEEK"
        /** v2.3.0 新增：切换运行方式（单程 / 折返 / 环形）。 */
        const val ACTION_SET_MODE = "com.mockrun.app.ACTION_SET_MODE"
        /** v2.3.0 新增：按绝对距离（米）定位，循环模式下用它才不会跳回第一轮。 */
        const val ACTION_SEEK_DISTANCE = "com.mockrun.app.ACTION_SEEK_DISTANCE"

        // Single-Point Virtual Location Actions
        const val ACTION_START_POINT_MOCK = "com.mockrun.app.ACTION_START_POINT_MOCK"
        const val ACTION_STOP_POINT_MOCK = "com.mockrun.app.ACTION_STOP_POINT_MOCK"
        /** 运行中切换路线/摇杆的分流范围，不必停下重开。 */
        const val ACTION_SET_TARGET_KEY = "com.mockrun.app.ACTION_SET_TARGET_KEY"
        const val EXTRA_LATITUDE = "extra_latitude"
        const val EXTRA_LONGITUDE = "extra_longitude"

        const val EXTRA_ROUTE = "extra_route"
        const val EXTRA_SPEED = "extra_speed"
        const val EXTRA_SEEK_PROGRESS = "extra_seek_progress"
        const val EXTRA_ROUTE_MODE = "extra_route_mode"
        const val EXTRA_SEEK_DISTANCE_M = "extra_seek_distance_m"
        /** 本次模拟的分流范围：null = 全局通用；非空 = `包名_用户id`，只让这条分流跟随。 */
        const val EXTRA_TARGET_KEY = "extra_target_key"
        /**
         * 停止/暂停等控制动作的**范围**：null = 全局范围，非空 = 该分流。
         *
         * 与 [EXTRA_TARGET_KEY] 分开命名，是因为 [EXTRA_TARGET_KEY] 在 [ACTION_START] 里是
         * 「这条路线给谁走」，而在 [ACTION_STOP] 里是「停哪个范围」—— 语义不同，不能混用，
         * 否则「停全局」会被理解成「把全局路线改成给某条分流」。
         */
        const val EXTRA_SCOPE = "extra_scope"

        const val PROVIDER_NAME = LocationManager.GPS_PROVIDER

        private const val PREFS_MOCK_SERVICE = "mock_location_service_prefs"

        private const val TAG = "MockLocationService"
        private const val KEY_IS_POINT_MOCK_ACTIVE = "key_is_point_mock_active"
        private const val KEY_SAVED_LAT = "key_saved_lat"
        private const val KEY_SAVED_LON = "key_saved_lon"
        /** 多范围路线快照（JSON 数组，见 [PersistedRun]）。 */
        private const val KEY_RUNS_JSON = "key_runs_json"
        /** 旧版单路线快照键，只用于把升级前的残留读出来一次。 */
        private const val KEY_IS_SIMULATION_ACTIVE_LEGACY = "key_is_sim_active"
        private const val KEY_SIM_SPEED = "key_sim_speed"
        private const val KEY_SIM_PROGRESS = "key_sim_progress"
        private const val KEY_SIM_DISTANCE_M = "key_sim_distance_m"
        private const val KEY_SIM_MODE = "key_sim_mode"
        private const val KEY_SAVED_ROUTE_B64 = "key_saved_route_b64"
        /** 路线快照格式前缀：Gson JSON（v2 起）。旧的无前缀 Base64 是 v2.2.0 的 Java 序列化，读不回来了。 */
        private const val ROUTE_SNAPSHOT_V2_PREFIX = "v2:"
    }

    @Inject lateinit var simulator: RouteSimulator
    @Inject lateinit var stateRepo: SimulationStateRepository
    @Inject lateinit var sensorEngine: SensorMockEngine

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.Default + serviceJob)
    private var pointMockJob: Job? = null

    private lateinit var locationManager: LocationManager
    private lateinit var mockEngine: MockLocationEngine
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * 一条路线运行的完整状态。
     *
     * 字段是 @Volatile 而不是不可变：服务的主线程（Intent 处理）要改速度/模式/续跑距离，
     * 模拟循环在 Dispatchers.Default 上读，跨线程可见性必须显式保证。
     */
    private class RouteRun(
        val scope: String,
        @Volatile var sessionId: Long,
        @Volatile var route: Route,
        @Volatile var speedKmh: Float,
        @Volatile var mode: RouteMode,
        @Volatile var distanceMeters: Double,
        @Volatile var progress: Float = 0f,
        @Volatile var job: Job? = null
    ) {
        @Volatile var lastNotifyAt: Long = 0L
        @Volatile var lastNotifiedPercent: Float = -1f
    }

    /** key = 范围（[SimulationScope.GLOBAL] 或规则键）。每个范围最多一条路线。 */
    private val runs = ConcurrentHashMap<String, RouteRun>()
    private var sessionCounter: Long = 0L

    /** 单点驻留任务是否在跑（与路线运行分开计数，避免互相取消）。 */
    @Volatile private var pointMockRunning = false
    @Volatile private var pointMockSession: Long = 0L

    private var lastNotifySummary: String = ""

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        mockEngine = MockLocationEngine(this)
        createNotificationChannel()
        val notif = buildNotification("Fake GPS 模拟服务已就绪")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == null) {
            // Service was resurrected by Android OS after being killed (START_STICKY)
            restorePersistedState()
            return START_STICKY
        }

        val action = intent.action ?: return START_STICKY

        // 录制必须读取真实 GPS；开始或恢复任何模拟前先把已采轨迹正常保存。
        if (TrackRecordState.isRecording.value && action in setOf(
                ACTION_START, ACTION_RESUME, ACTION_START_POINT_MOCK
            )) {
            Diag.i(TAG, "模拟请求与轨迹录制冲突，先停止并保存轨迹")
            startService(Intent(this, TrackRecordService::class.java).apply {
                this.action = TrackRecordService.ACTION_STOP
            })
        }

        when (action) {
            ACTION_START -> {
                val route = stateRepo.pendingRoute ?: readRouteExtra(intent)
                val speed = intent.getFloatExtra(EXTRA_SPEED, 8f)
                val scope = SimulationScope.of(intent.getStringExtra(EXTRA_TARGET_KEY))
                if (route != null) {
                    foreground("正在模拟: ${route.name} (${speed} km/h)")
                    startSimulation(route, speed, 0.0, modeOf(intent, route), scope)
                }
            }
            ACTION_PAUSE -> pauseRun(controlScope(intent))
            ACTION_RESUME -> resumeRun(controlScope(intent))
            ACTION_STOP -> if (intent.hasExtra(EXTRA_SCOPE)) stopRun(controlScope(intent)) else stopAllRuns()
            ACTION_SET_SPEED -> {
                val scope = controlScope(intent)
                changeSpeed(scope, intent.getFloatExtra(EXTRA_SPEED, runs[scope]?.speedKmh ?: 8f))
            }
            ACTION_SET_MODE -> setRouteMode(controlScope(intent), RouteMode.fromName(intent.getStringExtra(EXTRA_ROUTE_MODE)))
            ACTION_SEEK_DISTANCE -> {
                val scope = controlScope(intent)
                seekToDistance(scope, intent.getDoubleExtra(EXTRA_SEEK_DISTANCE_M, 0.0))
            }
            ACTION_SEEK -> {
                // 旧接口：进度 0..1，折算成距离后统一走距离续跑
                val scope = controlScope(intent)
                seekToDistance(scope, progressToDistance(scope, intent.getFloatExtra(EXTRA_SEEK_PROGRESS, 0f)))
            }
            ACTION_START_POINT_MOCK -> startPointMock(
                intent.getDoubleExtra(EXTRA_LATITUDE, 39.9042),
                intent.getDoubleExtra(EXTRA_LONGITUDE, 116.4074)
            )
            ACTION_SET_TARGET_KEY -> {
                // 兼容旧调用：只改全局通道的移动范围标记，不动任何一条已开跑的路线。
                com.mockrun.app.hook.HookStateBridge.setMovingSimulation(
                    moving = runs.containsKey(SimulationScope.GLOBAL) || stateRepo.isJoystickActive.value,
                    targetKey = intent.getStringExtra(EXTRA_TARGET_KEY)
                )
            }
            ACTION_STOP_POINT_MOCK -> stopPointMock()
        }
        return START_STICKY
    }

    /** 控制类动作（暂停/继续/停止/调速/拖动）的范围：缺省 = 全局。 */
    private fun controlScope(intent: Intent): String =
        SimulationScope.of(intent.getStringExtra(EXTRA_SCOPE))

    private fun readRouteExtra(intent: Intent): Route? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { intent.getSerializableExtra(EXTRA_ROUTE, Route::class.java) }
                .logFailure(TAG, "read EXTRA_ROUTE (T+)").getOrNull()
        } else {
            @Suppress("DEPRECATION")
            runCatching { intent.getSerializableExtra(EXTRA_ROUTE) as? Route }
                .logFailure(TAG, "read EXTRA_ROUTE (legacy)").getOrNull()
        }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 路线/单点仍在跑时，从最近任务划掉 App 不应停模拟：
        // 用户需要切到高德/微信/Keep 看效果，而 OPPO 的 o-stop 会在任务消失时杀进程。
        // 只有当前没有活动模拟时，才按“用户结束”清理。
        val sp = getSharedPreferences(PREFS_MOCK_SERVICE, Context.MODE_PRIVATE)
        val wasActive = pointMockJob?.isActive == true ||
            runs.isNotEmpty() ||
            sp.getBoolean(KEY_IS_POINT_MOCK_ACTIVE, false) ||
            sp.getString(KEY_RUNS_JSON, null).isNullOrEmpty().not()
        if (wasActive) {
            Diag.i(TAG, "task removed while mock active — keep foreground service")
            return
        }
        Diag.i(TAG, "task removed by user — stopping mock and clearing hook state")
        runCatching { stopAllRuns() }.logFailure(TAG, "stopAllRuns on task removal")
        runCatching { stopPointMock() }.logFailure(TAG, "stopPointMock on task removal")
        if (!stateRepo.isJoystickActive.value) {
            runCatching { com.mockrun.app.hook.HookStateBridge.update(this, false) }
                .logFailure(TAG, "clear hook state on task removal")
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.logFailure(TAG, "stopForeground on task removal")
        runCatching { stopSelf() }.logFailure(TAG, "stopSelf on task removal")
    }

    /**
     * 复活（START_STICKY）时恢复快照：单点优先，其次按范围恢复每一条路线。
     *
     * 旧版本只存一条路线（无范围），读取时按全局范围处理 —— 升级后第一次被杀重启不会丢模拟。
     */
    private fun restorePersistedState() {
        val sp = getSharedPreferences(PREFS_MOCK_SERVICE, Context.MODE_PRIVATE)
        val isPointActive = sp.getBoolean(KEY_IS_POINT_MOCK_ACTIVE, false)
        if (isPointActive) {
            val latBits = sp.getLong(KEY_SAVED_LAT, java.lang.Double.doubleToRawLongBits(39.9042))
            val lonBits = sp.getLong(KEY_SAVED_LON, java.lang.Double.doubleToRawLongBits(116.4074))
            val lat = java.lang.Double.longBitsToDouble(latBits)
            val lon = java.lang.Double.longBitsToDouble(lonBits)
            Diag.i(TAG, "Resurrected: restoring point mock $lat, $lon")
            startPointMock(lat, lon)
            return
        }

        val persisted = readPersistedRuns(sp)
        if (persisted.isNotEmpty()) {
            Diag.i(TAG, "Resurrected: restoring ${persisted.size} route run(s)")
            persisted.forEach { run ->
                runShepherd(
                    scope = run.scope,
                    route = run.route,
                    speed = run.speedKmh,
                    startDistanceMeters = run.distanceMeters,
                    mode = run.mode
                )
            }
            return
        }

        // 旧版快照：单条路线，没有范围字段
        if (sp.getBoolean(KEY_IS_SIMULATION_ACTIVE_LEGACY, false)) {
            val routeB64 = sp.getString(KEY_SAVED_ROUTE_B64, null)
            val savedRoute = routeB64?.let { deserializeRoute(it) }
            if (savedRoute != null) {
                val speed = sp.getFloat(KEY_SIM_SPEED, 8f)
                val mode = RouteMode.fromName(sp.getString(KEY_SIM_MODE, savedRoute.mode.name))
                val legacyProgress = if (sp.contains(KEY_SIM_PROGRESS)) {
                    sp.getFloat(KEY_SIM_PROGRESS, 0f).also { sp.edit().remove(KEY_SIM_PROGRESS).apply() }
                } else null
                val distance = if (sp.contains(KEY_SIM_DISTANCE_M)) {
                    sp.getFloat(KEY_SIM_DISTANCE_M, 0f).toDouble()
                } else {
                    savedRoute.totalDistanceMeters * (legacyProgress ?: 0f)
                }
                Diag.i(TAG, "Resurrected: restoring legacy route at ${distance.toInt()} m, mode=$mode")
                runShepherd(SimulationScope.GLOBAL, savedRoute.copy(mode = mode), speed, distance, mode)
            } else {
                Diag.w(TAG, "路线快照不可恢复，清理模拟状态并停止空服务")
                saveRunsSnapshot()
                stateRepo.onAllStopped()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun savePointMockState(active: Boolean, lat: Double = 0.0, lon: Double = 0.0) {
        getSharedPreferences(PREFS_MOCK_SERVICE, Context.MODE_PRIVATE).edit().apply {
            putBoolean(KEY_IS_POINT_MOCK_ACTIVE, active)
            if (active) {
                putLong(KEY_SAVED_LAT, java.lang.Double.doubleToRawLongBits(lat))
                putLong(KEY_SAVED_LON, java.lang.Double.doubleToRawLongBits(lon))
            }
            apply()
        }
    }

    /** 落盘快照用的纯数据（Gson 友好）。 */
    private data class PersistedRun(
        val scope: String,
        val routeSnapshot: String,
        val speedKmh: Float,
        val distanceMeters: Double,
        val mode: String
    )

    private fun readPersistedRuns(sp: android.content.SharedPreferences): List<PersistedRouteRun> {
        val json = sp.getString(KEY_RUNS_JSON, null) ?: return emptyList()
        val parsed = runCatching {
            Gson().fromJson(json, Array<PersistedRun>::class.java)?.toList().orEmpty()
        }.logFailure(TAG, "read persisted runs").getOrDefault(emptyList())
        return parsed.mapNotNull { run ->
            val route = deserializeRoute(run.routeSnapshot) ?: return@mapNotNull null
            val mode = RouteMode.fromName(run.mode)
            PersistedRouteRun(
                scope = run.scope,
                route = route.copy(mode = mode),
                speedKmh = run.speedKmh,
                distanceMeters = run.distanceMeters,
                mode = mode
            )
        }
    }

    private data class PersistedRouteRun(
        val scope: String,
        val route: Route,
        val speedKmh: Float,
        val distanceMeters: Double,
        val mode: RouteMode
    )

    private fun saveRunsSnapshot() {
        val snapshot = runs.values.map { run ->
            PersistedRun(
                scope = run.scope,
                routeSnapshot = serializeRoute(run.route),
                speedKmh = run.speedKmh,
                distanceMeters = run.distanceMeters,
                mode = run.mode.name
            )
        }
        val editor = getSharedPreferences(PREFS_MOCK_SERVICE, Context.MODE_PRIVATE).edit()
        if (snapshot.isEmpty()) {
            editor.remove(KEY_RUNS_JSON)
        } else {
            editor.putString(KEY_RUNS_JSON, Gson().toJson(snapshot))
        }
        editor.remove(KEY_IS_SIMULATION_ACTIVE_LEGACY)
        editor.apply()
    }

    /**
     * 路线快照：Gson JSON + `v2:` 前缀。
     *
     * 不能再用 Java 序列化：`Route` 加了 `mode` 字段后隐式 serialVersionUID 变化，
     * 旧快照反序列化必抛 `InvalidClassException`，被 runCatching 吞成 null，
     * 表现就是「服务被杀后复活，路线没了」。
     */
    private fun serializeRoute(route: Route): String = runCatching {
        ROUTE_SNAPSHOT_V2_PREFIX + Gson().toJson(route)
    }.logFailure(TAG, "serializeRoute", Diag.Level.DEBUG).getOrDefault("")

    private fun deserializeRoute(str: String): Route? = runCatching {
        when {
            str.startsWith(ROUTE_SNAPSHOT_V2_PREFIX) ->
                Gson().fromJson(str.removePrefix(ROUTE_SNAPSHOT_V2_PREFIX), Route::class.java)
            // v2.2.0 的旧 Base64 快照：UID 已变，读不回来，只能返回 null 走兜底路线
            else -> null
        }
    }.logFailure(TAG, "deserializeRoute", Diag.Level.DEBUG).getOrNull()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        runs.values.forEach { it.job?.cancel() }
        runs.clear()
        pointMockJob?.cancel()
        serviceJob.cancel()
        saveRunsSnapshot()
        savePointMockState(active = false)
        if (!stateRepo.isJoystickActive.value) {
            mockEngine.unregister()
            MockLocationEngine.forceCleanAllTestProviders(this)
        }
        releaseWakeLock()
        stateRepo.clearAllScopedRuns()
        if (!stateRepo.isJoystickActive.value) {
            com.mockrun.app.hook.HookStateBridge.setMovingSimulation(false, null)
            com.mockrun.app.hook.HookStateBridge.update(this, false)
            com.mockrun.app.hook.HookStateBridge.clearAllScopeFeeds()
            CoordinateConverter.flushRealLocation(this)
        }
    }

    // ---- Simulation Control ----

    private fun nextSession(): Long = ++sessionCounter

    /**
     * 启动/替换某个范围的路线。
     *
     * 同范围再次启动 = 换路线（旧循环取消）；其它范围正在跑的路线**不受影响**，
     * 这正是「全局与分流各跑各的路线」的实现点。
     */
    private fun startSimulation(
        route: Route,
        speedKmh: Float,
        startDistanceMeters: Double,
        mode: RouteMode = route.mode,
        scope: String = SimulationScope.GLOBAL
    ) {
        val key = SimulationScope.of(scope)

        // 同范围替换：先停掉这个范围原来的循环
        runs[key]?.job?.cancel()

        // 全局范围与单点/摇杆互斥（它们写的是同一条全局通道）；分流范围互不影响。
        if (key == SimulationScope.GLOBAL) {
            pointMockJob?.cancel()
            pointMockRunning = false
            savePointMockState(active = false)
            stateRepo.setPointMock(false)
        }

        val simRoute = route.copy(mode = mode)
        val run = RouteRun(
            scope = key,
            sessionId = nextSession(),
            route = simRoute,
            speedKmh = speedKmh,
            mode = mode,
            distanceMeters = startDistanceMeters.coerceAtLeast(0.0)
        )
        runs[key] = run

        // LSP 只能改写系统实际上报的点；室内/无 GNSS fix 时没有可改写事件。
        // 启动时先探测是否有真实定位，没有就强制 Provider 兜底，避免“LSP 已激活但完全没效果”。
        val hasHardwareFix = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) != null
        }.getOrDefault(false)

        // 先发布 active 配置，再决定是否注册 test provider：
        // 冷启动时 register() 读到的 isHookActive 必须已经是 true，否则会先给系统打上 mock 标记。
        simRoute.waypoints.firstOrNull()?.let { start ->
            com.mockrun.app.hook.HookStateBridge.update(
                context = this,
                active = true,
                lat = start.latitude,
                lon = start.longitude,
                alt = 20.0,
                bear = 0f,
                spd = speedKmh,
                scope = key,
                moving = true
            )
        }
        if (key == SimulationScope.GLOBAL) {
            com.mockrun.app.hook.HookStateBridge.setMovingSimulation(true, null)
        }

        // 只有全局路线才需要系统 mock provider；分流路线由目标进程内的 hook 读取，
        // 注册系统 provider 反而会把整台设备的定位一起改掉（破坏分流语义）。
        if (key == SimulationScope.GLOBAL && !mockEngine.isRegistered() &&
            !mockEngine.register(forceProvider = !hasHardwareFix && !HookChannelPrefs.isLspatch(this))
        ) {
            // LSPatch：Provider 注册失败不影响目标应用（改写发生在目标进程内），
            // 只要应用侧还在发布实时坐标就继续跑。只有非 LSPatch 通道才当成致命错误。
            if (HookChannelPrefs.isLspatch(this) && com.mockrun.app.hook.HookStateBridge.isHookActive) {
                Diag.w(TAG, "LSPatch: test provider unavailable — continue with in-target hook only")
            } else {
                com.mockrun.app.hook.HookStateBridge.clearScopeFeed(key)
                com.mockrun.app.hook.HookStateBridge.update(this, false)
                runs.remove(key)
                stateRepo.onScopedStopped(key)
                stateRepo.onError("权限不足：请在手机【开发者选项】中将 Fake GPS 设为「模拟位置信息应用」")
                stopSelfIfIdle()
                return
            }
        }

        saveRunsSnapshot()
        stateRepo.onScopedStarted(key, simRoute, speedKmh)
        updateNotification(runNotificationText())
        launchSimulationLoop(run)
    }

    /** 复活路径：直接按快照续跑，不重新走权限协商（进程被系统杀掉时权限必然还在）。 */
    private fun runShepherd(
        scope: String,
        route: Route,
        speed: Float,
        startDistanceMeters: Double,
        mode: RouteMode
    ) {
        val key = SimulationScope.of(scope)
        val run = RouteRun(
            scope = key,
            sessionId = nextSession(),
            route = route.copy(mode = mode),
            speedKmh = speed,
            mode = mode,
            distanceMeters = startDistanceMeters.coerceAtLeast(0.0)
        )
        runs[key] = run
        com.mockrun.app.hook.HookStateBridge.update(
            context = this,
            active = true,
            lat = route.waypoints.firstOrNull()?.latitude ?: 0.0,
            lon = route.waypoints.firstOrNull()?.longitude ?: 0.0,
            alt = 20.0,
            bear = 0f,
            spd = speed,
            scope = key,
            moving = true
        )
        if (key == SimulationScope.GLOBAL) {
            com.mockrun.app.hook.HookStateBridge.setMovingSimulation(true, null)
        }
        stateRepo.onScopedStarted(key, route, speed)
        launchSimulationLoop(run)
    }

    private fun launchSimulationLoop(run: RouteRun) {
        run.job?.cancel()
        run.job = serviceScope.launch {
            var completed = false
            val scope = run.scope
            val startedSession = run.sessionId
            simulator.simulateRoute(run.route, run.speedKmh, run.distanceMeters, run.mode)
                .collectLatest { point ->
                    val current = runs[scope]
                    if (current !== run || run.sessionId != startedSession || !isActive) return@collectLatest
                    injectLocation(point, scope)
                    run.progress = point.progressPercent
                    run.distanceMeters = point.distanceTraveled
                    stateRepo.onScopedLocation(scope, point)
                    if (scope == SimulationScope.GLOBAL) {
                        val dynamicSpeedKmh = point.speed * 3.6f
                        sensorEngine.updateTick(dynamicSpeedKmh, 1.0f)
                    }
                    if (shouldRefreshNotification(run, point.progressPercent)) {
                        updateNotification(runNotificationText())
                        saveRunsSnapshot()
                    }

                    if (point.isCompleted) {
                        completed = true
                        stateRepo.onScopedCompleted(scope)
                        com.mockrun.app.hook.HookStateBridge.clearScopeFeed(scope)
                        runs.remove(scope, run)
                        saveRunsSnapshot()
                        updateNotification(runNotificationText())
                        stopSelfIfIdle()
                    }
                }
            // 兜底：flow 正常结束却没发 isCompleted（路线不足两点、路线被删、ADB 推了空路线），
            // 不收拾的话前台服务与 24h WakeLock 会一直挂着。
            if (!completed && runs[scope] === run && run.sessionId == startedSession) {
                Diag.w(TAG, "simulateRoute 已结束但没收到 isCompleted，主动收尾 scope=$scope")
                stopRun(scope)
            }
        }
    }

    /** 通知节流：循环模式永不结束，每秒 notify 会整夜点亮息屏。 */
    private fun shouldRefreshNotification(run: RouteRun, progressPercent: Float): Boolean {
        val now = SystemClock.elapsedRealtime()
        val percentJumped = abs(progressPercent - run.lastNotifiedPercent) >= 0.01f
        if (now - run.lastNotifyAt >= 5_000L && (percentJumped || run.lastNotifiedPercent < 0f)) {
            run.lastNotifyAt = now
            run.lastNotifiedPercent = progressPercent
            return true
        }
        return false
    }

    /** 通知文案：一条路线时给进度，多条时给范围数量（逐条进度放不下）。 */
    private fun runNotificationText(): String {
        val active = runs.values.toList()
        return when {
            active.isEmpty() -> if (pointMockRunning) "单点虚拟定位生效中" else "Fake GPS 模拟服务已就绪"
            active.size == 1 -> {
                val run = active.first()
                val scopeLabel = if (run.scope == SimulationScope.GLOBAL) "全局" else "分流 ${run.scope}"
                "$scopeLabel · 进度 ${(run.progress * 100).toInt()}% · ${(run.distanceMeters / 1000.0).format(2)} km"
            }
            else -> "路线模拟中：${active.size} 条（全局 + 分流各自独立运行）"
        }
    }

    private fun pauseRun(scope: String) {
        val key = SimulationScope.of(scope)
        val run = runs[key] ?: return
        run.sessionId = nextSession()
        run.job?.cancel()
        run.job = null
        stateRepo.onScopedPaused(key, run.progress)
        if (key == SimulationScope.GLOBAL) sensorEngine.updateTick(0f, 0f)
        updateNotification(runNotificationText())
    }

    private fun pauseAllRuns() {
        runs.keys.toList().forEach { pauseRun(it) }
    }

    private fun resumeRun(scope: String) {
        val key = SimulationScope.of(scope)
        val run = runs[key] ?: return
        run.sessionId = nextSession()
        stateRepo.onScopedResumed(key)
        launchSimulationLoop(run)
        updateNotification(runNotificationText())
    }

    private fun stopRun(scope: String) {
        val key = SimulationScope.of(scope)
        val run = runs.remove(key) ?: return
        run.job?.cancel()
        run.job = null
        com.mockrun.app.hook.HookStateBridge.clearScopeFeed(key)
        if (key == SimulationScope.GLOBAL) {
            sensorEngine.updateTick(0f, 0f)
            if (!stateRepo.isJoystickActive.value) {
                com.mockrun.app.hook.HookStateBridge.setMovingSimulation(false, null)
                com.mockrun.app.hook.HookStateBridge.update(this, false)
                CoordinateConverter.flushRealLocation(this)
            }
        }
        stateRepo.onScopedStopped(key)
        saveRunsSnapshot()
        updateNotification(runNotificationText())
        stopSelfIfIdle()
    }

    private fun stopAllRuns() {
        val keys = runs.keys.toList()
        keys.forEach { stopRun(it) }
        if (keys.isEmpty()) {
            stateRepo.onAllStopped()
            if (!stateRepo.isJoystickActive.value) {
                com.mockrun.app.hook.HookStateBridge.setMovingSimulation(false, null)
                com.mockrun.app.hook.HookStateBridge.update(this, false)
            }
            saveRunsSnapshot()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** 没有路线、没有单点、没有摇杆时收掉前台服务，避免空转持有 WakeLock。 */
    private fun stopSelfIfIdle() {
        if (runs.isNotEmpty()) return
        if (pointMockJob?.isActive == true) return
        if (stateRepo.isJoystickActive.value) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        mockEngine.unregister()
        MockLocationEngine.forceCleanAllTestProviders(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun changeSpeed(scope: String, newSpeedKmh: Float) {
        val key = SimulationScope.of(scope)
        val run = runs[key] ?: return
        run.speedKmh = newSpeedKmh
        stateRepo.setScopedSpeed(key, newSpeedKmh)
        if (run.job?.isActive == true) {
            run.sessionId = nextSession()
            launchSimulationLoop(run)
        }
    }

    /** 按绝对距离续跑；进度条与旧广播都折算到米之后走这里。 */
    private fun seekToDistance(scope: String, distanceMeters: Double) {
        val key = SimulationScope.of(scope)
        val run = runs[key] ?: return
        run.distanceMeters = distanceMeters.coerceAtLeast(0.0)
        run.sessionId = nextSession()
        launchSimulationLoop(run)
    }

    private fun setRouteMode(scope: String, mode: RouteMode) {
        val key = SimulationScope.of(scope)
        val run = runs[key]
        if (run == null) {
            Diag.i(TAG, "运行方式切换为 $mode（scope=$key 当前无路线，仅记录）")
            return
        }
        run.mode = mode
        val updated = run.route.copy(mode = mode)
        run.route = updated
        Diag.i(TAG, "运行方式切换为 $mode (scope=$key)")
        saveRunsSnapshot()
        if (run.job?.isActive == true) {
            run.sessionId = nextSession()
            launchSimulationLoop(run)
        }
    }

    /** 兼容旧的「进度 0..1」入参：折算成绝对距离。 */
    private fun progressToDistance(scope: String, progress: Float): Double {
        val run = runs[SimulationScope.of(scope)] ?: return 0.0
        val lapDistance = if (run.mode == RouteMode.LOOP && run.route.closingGapMeters <= RouteSimulator.LOOP_MAX_GAP_M) {
            run.route.totalDistanceMeters + run.route.closingGapMeters
        } else {
            run.route.totalDistanceMeters
        }
        if (lapDistance <= 0.0) return 0.0
        val lapBase = if (run.mode == RouteMode.ONE_WAY) 0.0 else {
            kotlin.math.floor(run.distanceMeters / lapDistance) * lapDistance
        }
        return lapBase + lapDistance * progress.coerceIn(0f, 1f)
    }

    private fun modeOf(intent: Intent, route: Route): RouteMode {
        val raw = intent.getStringExtra(EXTRA_ROUTE_MODE)
        return if (raw != null) RouteMode.fromName(raw) else route.mode
    }

    private fun startPointMock(lat: Double, lon: Double) {
        // 单点驻留是「全局范围」的一种模拟：只和全局路线互斥，分流路线继续跑。
        runs[SimulationScope.GLOBAL]?.let { stopRun(SimulationScope.GLOBAL) }
        pointMockJob?.cancel()
        pointMockRunning = true

        // 同 route：先探测真实 fix，再发布配置并决定 Provider 兜底。
        val hasHardwareFix = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) != null
        }.getOrDefault(false)
        com.mockrun.app.hook.HookStateBridge.update(this, true, lat, lon, scope = SimulationScope.GLOBAL)
        if (!mockEngine.isRegistered() &&
            !mockEngine.register(forceProvider = !hasHardwareFix && !HookChannelPrefs.isLspatch(this))
        ) {
            // 同 startSimulation：LSPatch 通道下 Provider 注册失败不致命，目标进程内的模块仍会改写。
            if (HookChannelPrefs.isLspatch(this) && com.mockrun.app.hook.HookStateBridge.isHookActive) {
                Diag.w(TAG, "LSPatch: test provider unavailable — continue with in-target hook only")
            } else {
                pointMockRunning = false
                com.mockrun.app.hook.HookStateBridge.update(this, false, lat, lon)
                stateRepo.onError("权限不足：请在手机【开发者选项】中将 Fake GPS 设为「模拟位置信息应用」")
                stopSelfIfIdle()
                return
            }
        }

        savePointMockState(active = true, lat = lat, lon = lon)
        stateRepo.setPointMock(true, com.mockrun.app.domain.model.WayPoint(lat, lon))
        stateRepo.updateJoystickLocation(lat, lon)
        updateNotification("单点虚拟定位已生效: ${"%.4f".format(lat)}, ${"%.4f".format(lon)}")

        // IMMEDIATELY inject upon start!
        mockEngine.inject(
            latitude = lat,
            longitude = lon,
            altitude = 25.0,
            speedMps = 0f,
            bearingDeg = 0f,
            accuracyM = 1.0f
        )

        val session = ++pointMockSession
        pointMockJob = serviceScope.launch {
            var tick = 0
            // 真实 GNSS 静止时的水平误差典型值 3-8 m，而且是连续游走（有惯性），
            // 不是每 tick 独立重摇的白噪声。原实现用 ±0.000002°（约 ±0.22 m）的独立随机 ——
            // 散点是一个半径 0.22 m 的圆，比真实 GPS 稳定得多。改用 Ornstein-Uhlenbeck 过程近似。
            var ouLat = 0.0
            var ouLon = 0.0
            while (isActive && pointMockRunning && session == pointMockSession) {
                runCatching {
                    val ouStep = 0.000005
                    val ouRetain = 0.92
                    ouLat = ouLat * ouRetain + kotlin.random.Random.nextDouble(-0.6, 0.6) * ouStep
                    ouLon = ouLon * ouRetain + kotlin.random.Random.nextDouble(-0.6, 0.6) * ouStep
                    val currentLat = lat + ouLat
                    val currentLon = lon + ouLon
                    mockEngine.inject(
                        latitude = currentLat,
                        longitude = currentLon,
                        altitude = 25.0,
                        speedMps = 0f,
                        bearingDeg = 0f,
                        accuracyM = 1.0f
                    )

                    tick++
                    if (tick % 2 == 0) {
                        // Keep hook heartbeat alive across processes
                        com.mockrun.app.hook.HookStateBridge.update(
                            this@MockLocationService,
                            true,
                            currentLat,
                            currentLon,
                            25.0,
                            0f,
                            0f,
                            scope = SimulationScope.GLOBAL
                        )
                    }
                    if (tick % 20 == 0) {
                        updateNotification("单点虚拟定位生效中: ${"%.4f".format(lat)}, ${"%.4f".format(lon)}")
                    }
                }.logFailure(TAG, "point-mock tick", Diag.Level.DEBUG)
                delay(500) // 2Hz continuous injection
            }
        }
    }

    private fun stopPointMock() {
        pointMockRunning = false
        pointMockSession++
        pointMockJob?.cancel()
        savePointMockState(active = false)
        stateRepo.setPointMock(false)
        com.mockrun.app.hook.HookStateBridge.clearScopeFeed(SimulationScope.GLOBAL)
        // 摇杆活着时不要碰 HookStateBridge：update(false) 会把 is_active 清掉，
        // 摇杆的下一次注入之前目标应用会读到真实位置（观感就是「摇杆时好时坏」）。
        if (!stateRepo.isJoystickActive.value) {
            com.mockrun.app.hook.HookStateBridge.update(this, false)
            CoordinateConverter.flushRealLocation(this)
            if (runs.isEmpty()) {
                mockEngine.unregister()
                MockLocationEngine.forceCleanAllTestProviders(this)
            }
        }
        stopSelfIfIdle()
    }

    private fun injectLocation(point: SimulatedPoint, scope: String) {
        // 只有全局路线改系统级 provider；分流路线只喂 hook 的分流通道，
        // 否则「给微信单独跑的路线」会把整台设备的定位一起带走。
        if (SimulationScope.isGlobal(scope)) {
            mockEngine.inject(
                latitude = point.latitude,
                longitude = point.longitude,
                altitude = point.altitude,
                speedMps = point.speed,
                bearingDeg = point.bearing,
                accuracyM = 2.0f
            )
        }
        com.mockrun.app.hook.HookStateBridge.update(
            context = this,
            active = true,
            lat = point.latitude,
            lon = point.longitude,
            alt = point.altitude,
            bear = point.bearing,
            spd = point.speed,
            scope = scope,
            moving = true
        )
    }

    // ---- Foreground Notification & WakeLock ----

    private fun foreground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "模拟定位常驻通知与后台保活"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, MockLocationService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 102, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Fake GPS 定位模拟运行中")
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止模拟", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun updateNotification(contentText: String) {
        if (contentText == lastNotifySummary) return
        lastNotifySummary = contentText
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FakeGPS::SimulationWakeLock").apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(24 * 60 * 60 * 1000L) // 24 hours keep-alive
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    private fun Double.format(decimals: Int): String = "%.${decimals}f".format(this)
}
