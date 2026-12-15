package com.mockrun.app.ui.viewmodel

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mockrun.app.domain.model.Route
import com.mockrun.app.domain.model.MockSimulationMode
import com.mockrun.app.domain.model.SimulationState
import com.mockrun.app.core.location.CadenceMode
import com.mockrun.app.core.location.MockLocationService
import com.mockrun.app.core.location.RootSuBridge
import com.mockrun.app.core.location.SensorMockData
import com.mockrun.app.core.location.SensorMockEngine
import com.mockrun.app.core.location.SimulationStateRepository
import com.mockrun.app.util.InjectionModePrefs
import com.mockrun.app.core.location.PermissionCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import com.mockrun.app.core.data.repository.MultiTargetRepository
import com.mockrun.app.core.data.LastMockSelectionStore
import com.mockrun.app.domain.model.MultiTargetRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class SimulationViewModel @Inject constructor(
    private val stateRepo: SimulationStateRepository,
    val sensorEngine: SensorMockEngine,
    val rootBridge: RootSuBridge,
    val multiTargetRepo: MultiTargetRepository,
    val permissionCoordinator: PermissionCoordinator,
    private val lastMockSelectionStore: LastMockSelectionStore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context
) : ViewModel() {

    val state: StateFlow<SimulationState> = stateRepo.state
    val activeMode: StateFlow<MockSimulationMode> = stateRepo.activeMode
    val isJoystickActive: StateFlow<Boolean> = stateRepo.isJoystickActive
    val joystickLocation: StateFlow<com.mockrun.app.domain.model.WayPoint?> = stateRepo.joystickLocation
    val isPointMockActive: StateFlow<Boolean> = stateRepo.isPointMockActive
    val pointMockLocation: StateFlow<com.mockrun.app.domain.model.WayPoint?> = stateRepo.pointMockLocation
    val selectedTargetLocation: StateFlow<com.mockrun.app.domain.model.WayPoint?> = stateRepo.selectedTargetLocation
    val realPhysicalLocation: StateFlow<com.mockrun.app.domain.model.WayPoint?> = stateRepo.realPhysicalLocation
    val sensorState: StateFlow<SensorMockData> = sensorEngine.sensorState

    // Multi-tenant per-app virtualization rules
    val multiTargetRules: StateFlow<List<MultiTargetRule>> = multiTargetRepo.rules

    private val restoredSelection = lastMockSelectionStore.load()
    private val restoredTargetRule = restoredSelection.targetKey?.let { savedKey ->
        multiTargetRepo.rules.value.firstOrNull { it.key == savedKey }
    }

    // Currently active / focused app rule on map (null = Global Default Aiming)
    private val _activeTargetKey = MutableStateFlow(restoredTargetRule?.key)
    val activeTargetKey: StateFlow<String?> = _activeTargetKey.asStateFlow()

    /** 每个范围（全局 + 每条分流）各自的路线运行快照，供胶囊显示「运行中」。 */
    val scopedRuns: StateFlow<Map<String, com.mockrun.app.core.location.ScopedSimulation>> =
        stateRepo.scopedRuns

    fun setActiveTargetKey(key: String?) {
        val rule = key?.let { targetKey -> multiTargetRepo.rules.value.firstOrNull { it.key == targetKey } }
        _activeTargetKey.value = rule?.key
        lastMockSelectionStore.saveTargetKey(rule?.key)
        if (rule != null) {
            stateRepo.updateSelectedTarget(rule.latitude, rule.longitude)
            lastMockSelectionStore.saveLocation(rule.latitude, rule.longitude)
        }
        // 切换胶囊 = 切换界面聚焦的范围：路线进度、路线草稿、开始/停止按钮全部跟着切换。
        // 不再去改任何一条路线的生效范围 —— 每条路线在启动时就绑定死了自己的范围，
        // 全局与分流可以同时跑，切胶囊只影响「你现在看/操作哪一条」。
        stateRepo.setFocusedScope(rule?.key)
        if (stateRepo.isJoystickActive.value) {
            runCatching {
                val intent = Intent(
                    appContext,
                    com.mockrun.app.core.location.FloatingJoystickService::class.java
                ).apply {
                    // 只切范围：广播级联（ACTION_SET_SCOPE）不会移动全局点，
                    // 摇杆服务内部会把「分流自己的起点」换上来。
                    action = com.mockrun.app.core.location.FloatingJoystickService.ACTION_SET_SCOPE
                    putExtra(
                        com.mockrun.app.core.location.FloatingJoystickService.EXTRA_TARGET_KEY,
                        rule?.key ?: ""
                    )
                    if (rule != null) {
                        // 分流范围的起点 = 该分流自己的点位（不是全局点）。
                        putExtra(
                            com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LATITUDE,
                            rule.latitude
                        )
                        putExtra(
                            com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LONGITUDE,
                            rule.longitude
                        )
                    }
                }
                appContext.startService(intent)
            }
        }
    }

    fun addOrUpdateMultiTargetRule(rule: MultiTargetRule) {
        multiTargetRepo.addOrUpdateRule(rule)
    }

    fun removeMultiTargetRule(key: String) {
        multiTargetRepo.removeRule(key)
        if (_activeTargetKey.value == key) {
            _activeTargetKey.value = null
            lastMockSelectionStore.saveTargetKey(null)
        }
    }

    fun toggleMultiTargetRule(key: String, isEnabled: Boolean) {
        multiTargetRepo.toggleRule(key, isEnabled)
    }

    fun updateMultiTargetLocation(key: String, latitude: Double, longitude: Double) {
        multiTargetRepo.updateCoordinates(key, latitude, longitude)
        if (_activeTargetKey.value == key) {
            stateRepo.updateSelectedTarget(latitude, longitude)
            lastMockSelectionStore.saveLocation(latitude, longitude)
            // 手动给分流应用选点：摇杆正在跑时把摇杆原点搬到这里。
            // 否则实时通道会继续发布摇杆自己的位置，用户看到的是「选了点却不动，
            // 关掉摇杆才跳过去」——手动点必须立刻生效，并由它决定摇杆起点。
            syncJoystickOrigin(latitude, longitude)
        }
    }

    /**
     * 把悬浮摇杆的起点（以及当前注入点）搬到指定坐标。
     *
     * 只在摇杆运行时有意义：摇杆是「连续移动类」模拟的唯一数据源，
     * 手动选点不搬原点的话，实时通道会一直发布摇杆原来的位置。
     */
    fun syncJoystickOrigin(latitude: Double, longitude: Double) {
        if (!stateRepo.isJoystickActive.value) return
        runCatching {
            val intent = Intent(
                appContext,
                com.mockrun.app.core.location.FloatingJoystickService::class.java
            ).apply {
                action = com.mockrun.app.core.location.FloatingJoystickService.ACTION_SET_LOCATION
                putExtra(
                    com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LATITUDE,
                    latitude
                )
                putExtra(
                    com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LONGITUDE,
                    longitude
                )
            }
            appContext.startService(intent)
        }
    }

    fun setMultiTargetRuleMode(key: String, mode: com.mockrun.app.domain.model.TargetMockMode) {
        multiTargetRepo.setRuleMode(key, mode)
    }

    suspend fun getInstalledUserApps() = multiTargetRepo.getInstalledUserApps()

    private val _isRootAvailable = MutableStateFlow(false)
    val isRootAvailable: StateFlow<Boolean> = _isRootAvailable.asStateFlow()

    init {
        if (restoredSelection.targetKey != null && restoredTargetRule == null) {
            // 规则已删除时不再恢复失效 key，界面回退为全局。
            lastMockSelectionStore.saveTargetKey(null)
        }
        // 上次的目标点位 / 路线**不再**在冷启动时恢复：地图首屏必须落在真机真实位置上，
        // 只有「模拟参数设置页」的参数会跨会话保留。
        viewModelScope.launch {
            refreshRootAvailability()
            // root 状态已知后再应用「上次的开关意图」，避免把 false 当成用户选择落盘
            sensorEngine.applyPersistedIntent()
        }
    }

    /** 临时 Root 可能在应用运行期间才就绪；页面恢复时刷新共享状态。 */
    suspend fun refreshRootAvailability(probeResult: Boolean? = null) {
        _isRootAvailable.value = probeResult ?: rootBridge.isRootAvailable()
    }

    fun isRootConfirmed(): Boolean = rootBridge.isRootConfirmed()

    fun setCadenceEnabled(enabled: Boolean, currentSpeedKmh: Float = 8f) {
        viewModelScope.launch {
            val rootOk = rootBridge.isRootAvailable()
            _isRootAvailable.value = rootOk
            // 只传用户意图，root 门控在引擎里做（否则冷启动会把 enabled 落盘成 false）
            sensorEngine.setCadenceEnabled(enabled, currentSpeedKmh)
        }
    }

    fun setCadenceMode(mode: CadenceMode, customValue: Int = sensorEngine.sensorState.value.customCadence, currentSpeedKmh: Float = 8f) {
        sensorEngine.setCadenceMode(mode, customValue, currentSpeedKmh)
    }

    /** 运行中直接改自定义步频，下一个 tick 生效。 */
    fun setCustomCadence(spm: Int, currentSpeedKmh: Float = 8f) {
        sensorEngine.setCustomCadence(spm, currentSpeedKmh)
    }

    fun resetSteps() {
        sensorEngine.reset()
    }

    fun updateSelectedTarget(latitude: Double, longitude: Double) {
        stateRepo.updateSelectedTarget(latitude, longitude)
        lastMockSelectionStore.saveLocation(latitude, longitude)
    }

    fun updateRealPhysicalLocation(latitude: Double, longitude: Double) {
        stateRepo.updateRealPhysicalLocation(latitude, longitude)
    }

    private var startMockJob: Job? = null
    private var startSimJob: Job? = null

    fun startPointMock(context: Context, latitude: Double, longitude: Double) {
        startMockJob?.cancel()
        startMockJob = viewModelScope.launch {
            // Root 模式：注入前自动授予模拟权限（含全局开发者选项开关），避免弹「请前往开发者选项勾选」
            val issue = withContext(Dispatchers.IO) { resolveInjectionPermission(context) }
            if (issue != com.mockrun.app.util.PermissionIssueType.NONE) {
                when (issue) {
                    com.mockrun.app.util.PermissionIssueType.LOCATION_PERMISSION_MISSING ->
                        stateRepo.onError("缺少精确定位权限，请先授予权限")
                    com.mockrun.app.util.PermissionIssueType.MOCK_LOCATION_APP_NOT_SET ->
                        stateRepo.onError("请在手机【开发者选项】中将 Fake GPS 设为「模拟位置信息应用」")
                    else -> {}
                }
                return@launch
            }
            // Mutual exclusion must include paused/completed route state as well as Running.
            val routeStatus = stateRepo.state.value.status
            if (
                stateRepo.activeMode.value == MockSimulationMode.ROUTE ||
                stateRepo.state.value.route != null ||
                routeStatus is com.mockrun.app.domain.model.SimulationStatus.Running ||
                routeStatus is com.mockrun.app.domain.model.SimulationStatus.Paused
            ) {
                stopSimulation(context)
            }

            lastMockSelectionStore.saveLocation(latitude, longitude)
            stateRepo.setPointMock(true, com.mockrun.app.domain.model.WayPoint(latitude, longitude))
            stateRepo.updateJoystickLocation(latitude, longitude)
            // 选中了某条分流时，单点模拟也要落到该规则上：否则 hook 会给这条分流
            // 使用规则里旧的坐标，用户看到的是「选了应用、点了新位置，应用却不动」。
            _activeTargetKey.value?.let { key ->
                multiTargetRepo.rules.value.firstOrNull { it.key == key }?.let { rule ->
                    if (rule.latitude != latitude || rule.longitude != longitude) {
                        multiTargetRepo.updateCoordinates(key, latitude, longitude)
                    }
                }
            }
            com.mockrun.app.hook.HookStateBridge.update(context, true, latitude, longitude)

            if (stateRepo.isJoystickActive.value) {
                val intent = Intent(context, com.mockrun.app.core.location.FloatingJoystickService::class.java).apply {
                    action = com.mockrun.app.core.location.FloatingJoystickService.ACTION_SET_LOCATION
                    putExtra(com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LATITUDE, latitude)
                    putExtra(com.mockrun.app.core.location.FloatingJoystickService.EXTRA_LONGITUDE, longitude)
                    // 手动选点即新的摇杆起点；同时把范围对齐到当前胶囊，
                    // 避免「点了分流应用的点位，摇杆却还在给全局走」。
                    putExtra(
                        com.mockrun.app.core.location.FloatingJoystickService.EXTRA_TARGET_KEY,
                        _activeTargetKey.value
                    )
                }
                context.startService(intent)
            } else {
                val intent = Intent(context, MockLocationService::class.java).apply {
                    action = MockLocationService.ACTION_START_POINT_MOCK
                    putExtra(MockLocationService.EXTRA_LATITUDE, latitude)
                    putExtra(MockLocationService.EXTRA_LONGITUDE, longitude)
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }

    fun stopPointMock(context: Context) {
        startMockJob?.cancel()
        stateRepo.setPointMock(false)
        com.mockrun.app.hook.HookStateBridge.update(context, false)
        com.mockrun.app.core.location.MockLocationEngine.forceCleanAllTestProviders(context)
        com.mockrun.app.core.location.CoordinateConverter.flushRealLocation(context)
        viewModelScope.launch(Dispatchers.IO) {
            if (InjectionModePrefs.isRootMode(context) && rootBridge.isRootAvailable()) {
                rootBridge.restoreScanningHardware()
            }
        }
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_STOP_POINT_MOCK
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun setJoystickSize(context: Context, sizeDp: Int) {
        val intent = Intent(context, com.mockrun.app.core.location.FloatingJoystickService::class.java).apply {
            action = com.mockrun.app.core.location.FloatingJoystickService.ACTION_SET_SIZE
            putExtra(com.mockrun.app.core.location.FloatingJoystickService.EXTRA_SIZE_DP, sizeDp)
        }
        context.startService(intent)
    }

    fun startSimulation(context: Context, route: Route, speedKmh: Float) {
        startSimJob?.cancel()
        startSimJob = viewModelScope.launch {
            // Root 模式：注入前自动授予模拟权限（含全局开发者选项开关），避免弹「请前往开发者选项勾选」
            val issue = withContext(Dispatchers.IO) { resolveInjectionPermission(context) }
            if (issue != com.mockrun.app.util.PermissionIssueType.NONE) {
                when (issue) {
                    com.mockrun.app.util.PermissionIssueType.LOCATION_PERMISSION_MISSING ->
                        stateRepo.onError("缺少精确定位权限，请先授予权限")
                    com.mockrun.app.util.PermissionIssueType.MOCK_LOCATION_APP_NOT_SET ->
                        stateRepo.onError("请在手机【开发者选项】中将 Fake GPS 设为「模拟位置信息应用」")
                    else -> {}
                }
                return@launch
            }

            // 互斥只发生在「同一个范围」内：全局路线开跑会顶掉单点/摇杆（它们写同一条全局通道），
            // 分流路线不影响全局模拟，也不影响别的分流 —— 那正是并行多路线的前提。
            val scopeKey = _activeTargetKey.value
            if (scopeKey == null) {
                if (stateRepo.isPointMockActive.value) {
                    stopPointMock(context)
                }
                if (stateRepo.isJoystickActive.value) {
                    context.stopService(Intent(context, com.mockrun.app.core.location.FloatingJoystickService::class.java))
                }
            }

            stateRepo.prepareRoute(route)
            val intent = Intent(context, MockLocationService::class.java).apply {
                action = MockLocationService.ACTION_START
                if (route.waypoints.size <= 50) {
                    putExtra(MockLocationService.EXTRA_ROUTE, route)
                }
                putExtra(MockLocationService.EXTRA_SPEED, speedKmh)
                // 路线范围：全局通用（null）或只给当前选中的分流应用。
                putExtra(MockLocationService.EXTRA_TARGET_KEY, scopeKey)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }

    /**
     * 统一权限与注入环境校验入口。
     * 由 PermissionCoordinator 统一处理 Root 自动授权时序、appops 命令及免 Root 引导。
     */
    suspend fun resolveInjectionPermission(context: Context): com.mockrun.app.util.PermissionIssueType {
        return permissionCoordinator.resolvePermission(context)
    }

    /** 暂停：只暂停当前聚焦范围的路线，其它范围照常跑。 */
    fun pauseSimulation(context: Context) {
        sendCommand(context, MockLocationService.ACTION_PAUSE)
    }

    fun resumeSimulation(context: Context) {
        sendCommand(context, MockLocationService.ACTION_RESUME)
    }

    /**
     * 停止当前聚焦范围的路线。
     *
     * 全局与分流的清理动作不同：全局还要收回 test provider、清系统级残留；
     * 分流只清自己那条通道。这里只做与范围无关的收尾，具体按范围在服务里处理。
     */
    fun stopSimulation(context: Context) {
        val scopeKey = _activeTargetKey.value
        if (scopeKey == null) {
            com.mockrun.app.hook.HookStateBridge.update(context, false)
            com.mockrun.app.core.location.MockLocationEngine.forceCleanAllTestProviders(context)
            com.mockrun.app.core.location.CoordinateConverter.flushRealLocation(context)
            viewModelScope.launch(Dispatchers.IO) {
                if (InjectionModePrefs.isRootMode(context) && rootBridge.isRootAvailable()) {
                    rootBridge.restoreScanningHardware()
                }
            }
        } else {
            com.mockrun.app.hook.HookStateBridge.clearScopeFeed(scopeKey)
        }
        sendCommand(context, MockLocationService.ACTION_STOP)
    }

    fun setSpeed(context: Context, speedKmh: Float) {
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_SET_SPEED
            putExtra(MockLocationService.EXTRA_SPEED, speedKmh)
            putExtra(MockLocationService.EXTRA_SCOPE, _activeTargetKey.value.orEmpty())
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /** 运行中切换单程 / 折返 / 环形：服务端按绝对距离续跑，不会跳回圈首。 */
    fun setRouteMode(context: Context, mode: com.mockrun.app.domain.model.RouteMode) {
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_SET_MODE
            putExtra(MockLocationService.EXTRA_ROUTE_MODE, mode.name)
            putExtra(MockLocationService.EXTRA_SCOPE, _activeTargetKey.value.orEmpty())
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    fun seekTo(context: Context, progressPercent: Float) {
        val intent = Intent(context, MockLocationService::class.java).apply {
            action = MockLocationService.ACTION_SEEK
            putExtra(MockLocationService.EXTRA_SEEK_PROGRESS, progressPercent)
            putExtra(MockLocationService.EXTRA_SCOPE, _activeTargetKey.value.orEmpty())
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Checks if this app is designated as the Mock Location app in Developer Options.
     */
    fun isMockLocationEnabled(context: Context): Boolean {
        val appOpsManager = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10+: OPSTR_MOCK_LOCATION
                val mode = appOpsManager.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_MOCK_LOCATION,
                    Process.myUid(),
                    context.packageName
                )
                mode == AppOpsManager.MODE_ALLOWED
            } else {
                @Suppress("DEPRECATION")
                val mode = appOpsManager.checkOpNoThrow(
                    AppOpsManager.OPSTR_MOCK_LOCATION,
                    Process.myUid(),
                    context.packageName
                )
                mode == AppOpsManager.MODE_ALLOWED
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sendCommand(context: Context, action: String) {
        val intent = Intent(context, MockLocationService::class.java).apply {
            this.action = action
            putExtra(MockLocationService.EXTRA_SCOPE, _activeTargetKey.value.orEmpty())
        }
        ContextCompat.startForegroundService(context, intent)
    }
}
