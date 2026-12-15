package com.mockrun.app.core.location

import com.mockrun.app.domain.model.Route
import com.mockrun.app.domain.model.MockSimulationMode
import com.mockrun.app.domain.model.SimulatedPoint
import com.mockrun.app.domain.model.SimulationState
import com.mockrun.app.domain.model.SimulationStatus
import com.mockrun.app.domain.model.WayPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 路线模拟的「生效范围」。
 *
 * 全局范围（[GLOBAL]，空串）与每一条应用分流（规则键 `包名_用户id`）各自拥有**独立的**
 * 路线与运行状态：两条路线可以同时开跑，hook 侧按分流优先级取值 —— 目标应用命中自己的
 * 分流时用它自己的路线/点位，没命中时才回落到全局路线。
 *
 * 空串而不是 null：范围键要作为 StateFlow map 的键、ContentProvider 的 `arg`、JSON 的字段名，
 * 三处都不接受 null，统一成空串可以少一层空判断。
 */
object SimulationScope {
    /** 全局通用范围。 */
    const val GLOBAL: String = ""

    /** 胶囊选中的规则键（null = 全局）→ 范围键。 */
    fun of(targetKey: String?): String = targetKey.orEmpty()

    /** 范围键 → 规则键（全局返回 null）。 */
    fun targetKeyOf(scope: String): String? = scope.takeIf { it.isNotEmpty() }

    fun isGlobal(scope: String): Boolean = scope.isEmpty()
}

/**
 * 单个范围内的路线运行快照。
 *
 * [scope] 为空串表示全局；[route] 为该范围自己的路线（不是「当前界面显示的那条」）。
 * 所有字段不可变，服务每 tick 用 copy 发布，UI 侧只读。
 */
data class ScopedSimulation(
    val scope: String = SimulationScope.GLOBAL,
    val status: SimulationStatus = SimulationStatus.Idle,
    val route: Route? = null,
    val speedKmh: Float = 8f,
    val progressPercent: Float = 0f,
    val currentWayPoint: WayPoint? = null,
    val distanceTraveledMeters: Double = 0.0,
    val bearing: Float = 0f,
    val lapIndex: Int = 0,
    val startTimeMs: Long? = null,
    val pausedElapsedMs: Long = 0L,
    val elapsedTimeMs: Long = 0L
) {
    val isActive: Boolean
        get() = status is SimulationStatus.Running || status is SimulationStatus.Paused

    fun toState(nowMs: Long = System.currentTimeMillis()): SimulationState {
        val runElapsed = startTimeMs?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L
        return SimulationState(
            status = status,
            currentWayPoint = currentWayPoint,
            progressPercent = progressPercent,
            distanceTraveledMeters = distanceTraveledMeters,
            elapsedTimeMs = pausedElapsedMs + runElapsed,
            speedKmh = speedKmh,
            bearing = bearing,
            route = route,
            startTimeMs = startTimeMs,
            pausedElapsedMs = pausedElapsedMs,
            lapIndex = lapIndex
        )
    }
}

/**
 * Singleton state holder shared between [MockLocationService] (writer)
 * and ViewModels (readers). This avoids the need for service binding.
 *
 * 路线状态按范围（全局 + 每条分流）分别保存到 [scopedRuns]；[state] 始终是**当前聚焦范围**
 * 的视图 —— 地图胶囊切到哪条分流，[state] 就显示那条分流的路线与进度，
 * 这样既支持并行多路线，又不用把所有界面改成显式传 scope。
 */
@Singleton
class SimulationStateRepository @Inject constructor() {

    private val _scopedRuns = MutableStateFlow<Map<String, ScopedSimulation>>(emptyMap())

    /** 每个生效范围（key = [SimulationScope.GLOBAL] 或规则键）的路线运行快照。 */
    val scopedRuns: StateFlow<Map<String, ScopedSimulation>> = _scopedRuns.asStateFlow()

    private val _state = MutableStateFlow(SimulationState())
    val state: StateFlow<SimulationState> = _state.asStateFlow()

    val currentState: SimulationState get() = _state.value

    private val _activeMode = MutableStateFlow(MockSimulationMode.NONE)
    val activeMode: StateFlow<MockSimulationMode> = _activeMode.asStateFlow()

    /** 当前聚焦范围（胶囊选中的分流；空串 = 全局）。 */
    @Volatile
    private var focusedScope: String = SimulationScope.GLOBAL

    /** 某个范围是否有路线在跑（含暂停）。 */
    fun isScopeActive(scope: String): Boolean =
        _scopedRuns.value[SimulationScope.of(scope)]?.isActive == true

    /** 所有正在跑（含暂停）的范围。 */
    fun activeScopes(): List<String> = _scopedRuns.value.values.filter { it.isActive }.map { it.scope }

    fun scopedRun(scope: String): ScopedSimulation? = _scopedRuns.value[SimulationScope.of(scope)]

    /**
     * 切换界面聚焦范围：把 [state] 切成该范围的运行快照。
     *
     * 界面（地图抽屉、路线页）只读 [state]，所以切胶囊时不需要改动它们的读取方式；
     * 该范围没有路线时 [state] 回到 Idle（但其它范围的路线仍在后台跑）。
     */
    fun setFocusedScope(scope: String?) {
        val normalized = SimulationScope.of(scope)
        if (normalized == focusedScope) {
            republishFocusedState()
            return
        }
        focusedScope = normalized
        republishFocusedState()
        refreshActiveMode()
    }

    fun focusedScope(): String = focusedScope

    private fun republishFocusedState() {
        val run = _scopedRuns.value[focusedScope]
        _state.value = run?.toState() ?: SimulationState()
    }

    private fun putRun(run: ScopedSimulation) {
        val next = _scopedRuns.value.toMutableMap()
        next[run.scope] = run
        _scopedRuns.value = next
        if (run.scope == focusedScope) republishFocusedState()
        refreshActiveMode()
    }

    private fun removeRun(scope: String) {
        val next = _scopedRuns.value.toMutableMap()
        next.remove(scope)
        _scopedRuns.value = next
        if (next.isEmpty()) _pendingRoute = null
        if (scope == focusedScope) republishFocusedState()
        refreshActiveMode()
    }

    /**
     * 路线 / 单点 / 摇杆 都靠这一张表决定 [activeMode]，但它只描述「当前聚焦范围」。
     * 其它范围的路线仍在跑，不参与这里的互斥判断 —— 全局与分流本来就是并行关系。
     */
    private fun refreshActiveMode() {
        _activeMode.value = when {
            _isJoystickActive.value -> MockSimulationMode.JOYSTICK
            _scopedRuns.value[focusedScope]?.isActive == true -> MockSimulationMode.ROUTE
            _isPointMockActive.value -> MockSimulationMode.SINGLE_POINT
            else -> MockSimulationMode.NONE
        }
    }

    // Independent Joystick Simulation State (decoupled from route simulation)
    private val _isJoystickActive = MutableStateFlow(false)
    val isJoystickActive: StateFlow<Boolean> = _isJoystickActive.asStateFlow()

    private val _joystickLocation = MutableStateFlow<WayPoint?>(null)
    val joystickLocation: StateFlow<WayPoint?> = _joystickLocation.asStateFlow()

    fun setJoystickActive(active: Boolean) {
        _isJoystickActive.value = active
        if (active) {
            // 摇杆与「全局范围」的路线互斥（两者都往全局通道发布坐标）；
            // 分流范围自己的路线不受影响 —— 它们各走各的分流通道。
            clearScopedRun(SimulationScope.GLOBAL)
            clearPointMockState()
            _activeMode.value = MockSimulationMode.JOYSTICK
        } else {
            _joystickLocation.value = null
            refreshActiveMode()
        }
    }

    fun updateJoystickLocation(latitude: Double, longitude: Double) {
        _joystickLocation.value = WayPoint(latitude, longitude)
    }

    // Single-Point Virtual Mock Location (单点定点驻留模拟)
    private val _isPointMockActive = MutableStateFlow(false)
    val isPointMockActive: StateFlow<Boolean> = _isPointMockActive.asStateFlow()

    private val _pointMockLocation = MutableStateFlow<WayPoint?>(null)
    val pointMockLocation: StateFlow<WayPoint?> = _pointMockLocation.asStateFlow()

    // Selected / Target Virtual Location (persisted across screens even when mock is not active)
    private val _selectedTargetLocation = MutableStateFlow<WayPoint?>(null)
    val selectedTargetLocation: StateFlow<WayPoint?> = _selectedTargetLocation.asStateFlow()

    // Real Device Physical Location (captured from hardware GPS/sensors)
    private val _realPhysicalLocation = MutableStateFlow<WayPoint?>(null)
    val realPhysicalLocation: StateFlow<WayPoint?> = _realPhysicalLocation.asStateFlow()

    fun updateSelectedTarget(latitude: Double, longitude: Double) {
        _selectedTargetLocation.value = WayPoint(latitude, longitude)
    }

    fun updateRealPhysicalLocation(latitude: Double, longitude: Double) {
        _realPhysicalLocation.value = WayPoint(latitude, longitude)
    }

    fun setPointMock(active: Boolean, location: WayPoint? = null) {
        if (active) {
            clearScopedRun(SimulationScope.GLOBAL)
        }
        _isPointMockActive.value = active
        _pointMockLocation.value = if (active) location else null
        if (active && location != null) {
            _selectedTargetLocation.value = location
        }
        refreshActiveMode()
    }

    private fun clearPointMockState() {
        _isPointMockActive.value = false
        _pointMockLocation.value = null
    }

    // Pending Route for IPC-free simulation startup
    private var _pendingRoute: Route? = null
    val pendingRoute: Route? get() = _pendingRoute

    fun prepareRoute(route: Route) {
        _pendingRoute = route
    }

    // ---- 按范围的路线运行 ----

    /**
     * 某个范围开始跑一条路线。
     *
     * 只影响该范围：全局开跑不会踢掉某条分流正在跑的路线，反之亦然。
     * 摇杆与单点只在**全局范围**与路线互斥（它们发布的是同一条全局通道）。
     */
    fun onScopedStarted(scope: String, route: Route, speedKmh: Float) {
        val key = SimulationScope.of(scope)
        _pendingRoute = route
        if (key == SimulationScope.GLOBAL) {
            _isPointMockActive.value = false
            _pointMockLocation.value = null
            _isJoystickActive.value = false
            _joystickLocation.value = null
        }
        putRun(
            ScopedSimulation(
                scope = key,
                status = SimulationStatus.Running,
                route = route,
                speedKmh = speedKmh,
                startTimeMs = System.currentTimeMillis()
            )
        )
        _activeMode.value = MockSimulationMode.ROUTE
    }

    fun onScopedLocation(scope: String, point: SimulatedPoint) {
        val key = SimulationScope.of(scope)
        val cur = _scopedRuns.value[key] ?: return
        val runElapsed = cur.startTimeMs?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
        putRun(
            cur.copy(
                currentWayPoint = WayPoint(point.latitude, point.longitude, point.altitude),
                progressPercent = point.progressPercent,
                distanceTraveledMeters = point.distanceTraveled,
                bearing = point.bearing,
                lapIndex = point.lapIndex,
                elapsedTimeMs = cur.pausedElapsedMs + runElapsed
            )
        )
    }

    fun onScopedPaused(scope: String, progressPercent: Float) {
        val key = SimulationScope.of(scope)
        val cur = _scopedRuns.value[key] ?: return
        val runElapsed = cur.startTimeMs?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) } ?: 0L
        putRun(
            cur.copy(
                status = SimulationStatus.Paused,
                progressPercent = progressPercent,
                pausedElapsedMs = cur.pausedElapsedMs + runElapsed,
                startTimeMs = null
            )
        )
        _activeMode.value = MockSimulationMode.ROUTE
    }

    fun onScopedResumed(scope: String) {
        val key = SimulationScope.of(scope)
        val cur = _scopedRuns.value[key] ?: return
        putRun(cur.copy(status = SimulationStatus.Running, startTimeMs = System.currentTimeMillis()))
        _activeMode.value = MockSimulationMode.ROUTE
    }

    fun onScopedCompleted(scope: String) {
        val key = SimulationScope.of(scope)
        val cur = _scopedRuns.value[key] ?: return
        putRun(cur.copy(status = SimulationStatus.Completed, progressPercent = 1f, startTimeMs = null))
        refreshActiveMode()
    }

    fun onScopedStopped(scope: String) {
        removeRun(SimulationScope.of(scope))
        if (_scopedRuns.value.isEmpty()) _pendingRoute = null
    }

    fun clearAllScopedRuns() {
        _scopedRuns.value = emptyMap()
        _pendingRoute = null
        republishFocusedState()
        refreshActiveMode()
    }

    fun setScopedSpeed(scope: String, speedKmh: Float) {
        val key = SimulationScope.of(scope)
        val cur = _scopedRuns.value[key] ?: return
        putRun(cur.copy(speedKmh = speedKmh))
    }

    private fun clearScopedRun(scope: String) {
        if (_scopedRuns.value.containsKey(scope)) removeRun(scope)
    }

    // ---- 兼容旧的单范围入口（默认作用在聚焦范围上） ----

    fun onSimulationStarted(route: Route, speedKmh: Float) {
        onScopedStarted(focusedScope, route, speedKmh)
    }

    fun onLocationUpdate(point: SimulatedPoint) {
        onScopedLocation(focusedScope, point)
    }

    fun onPaused(progressPercent: Float) {
        onScopedPaused(focusedScope, progressPercent)
    }

    fun onSimulationCompleted() {
        onScopedCompleted(focusedScope)
    }

    /** 停止当前聚焦范围的路线；全局与分流的其它路线保持不动。 */
    fun onStopped() {
        onScopedStopped(focusedScope)
    }

    fun onAllStopped() {
        clearAllScopedRuns()
    }

    fun onError(message: String) {
        val key = focusedScope
        val cur = _scopedRuns.value[key]
        val base = cur ?: ScopedSimulation(scope = key)
        putRun(base.copy(status = SimulationStatus.Error(message), startTimeMs = null))
    }

    fun setSpeed(speedKmh: Float) {
        setScopedSpeed(focusedScope, speedKmh)
    }
}
