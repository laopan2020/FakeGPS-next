package com.mockrun.app.core.location

import com.mockrun.app.domain.model.MockSimulationMode
import com.mockrun.app.domain.model.SimulatedPoint
import com.mockrun.app.domain.model.Route
import com.mockrun.app.domain.model.SimulationStatus
import com.mockrun.app.domain.model.WayPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimulationStateRepositoryTest {

    private val route = Route(
        name = "test route",
        waypoints = listOf(
            WayPoint(31.2304, 121.4737),
            WayPoint(31.2314, 121.4747)
        )
    )

    @Test
    fun `starting point mock clears paused route state atomically`() {
        val repository = SimulationStateRepository()
        repository.onSimulationStarted(route, 8f)
        repository.onPaused(0.4f)

        repository.setPointMock(true, WayPoint(30.0, 120.0))

        assertEquals(MockSimulationMode.SINGLE_POINT, repository.activeMode.value)
        assertTrue(repository.isPointMockActive.value)
        assertEquals(SimulationStatus.Idle, repository.state.value.status)
        assertNull(repository.state.value.route)
        assertNull(repository.pendingRoute)
    }

    @Test
    fun `starting route clears point and joystick ownership`() {
        val repository = SimulationStateRepository()
        repository.setPointMock(true, WayPoint(30.0, 120.0))
        repository.setJoystickActive(true)

        repository.onSimulationStarted(route, 10f)

        assertEquals(MockSimulationMode.ROUTE, repository.activeMode.value)
        assertFalse(repository.isPointMockActive.value)
        assertFalse(repository.isJoystickActive.value)
        assertNull(repository.pointMockLocation.value)
        assertEquals(route, repository.state.value.route)
        assertEquals(SimulationStatus.Running, repository.state.value.status)
    }

    @Test
    fun `paused route still owns injection mode`() {
        val repository = SimulationStateRepository()
        repository.onSimulationStarted(route, 6f)

        repository.onPaused(0.25f)

        assertEquals(MockSimulationMode.ROUTE, repository.activeMode.value)
        assertEquals(SimulationStatus.Paused, repository.state.value.status)
    }

    @Test
    fun `joystick transition cannot coexist with planned route`() {
        val repository = SimulationStateRepository()
        repository.onSimulationStarted(route, 6f)

        repository.setJoystickActive(true)

        assertEquals(MockSimulationMode.JOYSTICK, repository.activeMode.value)
        assertEquals(SimulationStatus.Idle, repository.state.value.status)
        assertNull(repository.state.value.route)
    }

    @Test
    fun `stopping point mock releases mode without clearing a planned overlay route`() {
        val repository = SimulationStateRepository()
        repository.setPointMock(true, WayPoint(30.0, 120.0))

        repository.setPointMock(false)

        assertEquals(MockSimulationMode.NONE, repository.activeMode.value)
        assertFalse(repository.isPointMockActive.value)
        assertNull(repository.pointMockLocation.value)
    }

    // ---- 多范围并行：全局与分流各跑各的路线 ----

    private val ruleRoute = Route(
        name = "rule route",
        waypoints = listOf(
            WayPoint(30.0, 120.0),
            WayPoint(30.1, 120.1)
        )
    )

    @Test
    fun `global and per-app routes run at the same time`() {
        val repository = SimulationStateRepository()
        repository.onScopedStarted(SimulationScope.GLOBAL, route, 8f)
        repository.onScopedStarted("com.example.app_0", ruleRoute, 20f)

        assertEquals(2, repository.scopedRuns.value.size)
        assertEquals(
            setOf(SimulationScope.GLOBAL, "com.example.app_0"),
            repository.activeScopes().toSet()
        )
        assertEquals(ruleRoute, repository.scopedRuns.value["com.example.app_0"]?.route)
    }

    @Test
    fun `starting a diversion route leaves the global run untouched`() {
        val repository = SimulationStateRepository()
        repository.onScopedStarted(SimulationScope.GLOBAL, route, 8f)
        repository.onScopedLocation(SimulationScope.GLOBAL, SimulatedPoint(
            latitude = 31.2305, longitude = 121.4738, altitude = 20.0,
            bearing = 0f, speed = 2.0f, progressPercent = 0.42f, distanceTraveled = 300.0
        ))

        repository.onScopedStarted("com.example.app_0", ruleRoute, 20f)

        val global = repository.scopedRuns.value[SimulationScope.GLOBAL]
        assertEquals(0.42f, global?.progressPercent ?: 0f, 0.0001f)
        assertEquals(300.0, global?.distanceTraveledMeters ?: 0.0, 0.0001)
        assertEquals(SimulationStatus.Running, global?.status)
    }

    @Test
    fun `focused state follows the capsule and stopping one scope keeps the other`() {
        val repository = SimulationStateRepository()
        repository.onScopedStarted(SimulationScope.GLOBAL, route, 8f)
        repository.onScopedStarted("com.example.app_0", ruleRoute, 20f)

        repository.setFocusedScope("com.example.app_0")
        assertEquals(ruleRoute, repository.state.value.route)

        repository.onScopedStopped("com.example.app_0")
        assertEquals(SimulationStatus.Idle, repository.state.value.status)
        assertEquals(listOf(SimulationScope.GLOBAL), repository.activeScopes())

        repository.setFocusedScope(null)
        assertEquals(route, repository.state.value.route)
        assertEquals(SimulationStatus.Running, repository.state.value.status)
    }

    @Test
    fun `single point mock only clears the global route`() {
        val repository = SimulationStateRepository()
        repository.onScopedStarted(SimulationScope.GLOBAL, route, 8f)
        repository.onScopedStarted("com.example.app_0", ruleRoute, 20f)

        repository.setPointMock(true, WayPoint(30.0, 120.0))

        assertTrue(repository.isPointMockActive.value)
        assertEquals(listOf("com.example.app_0"), repository.activeScopes())
        assertEquals(ruleRoute, repository.scopedRuns.value["com.example.app_0"]?.route)
    }

    @Test
    fun `per-scope progress never bleeds between scopes`() {
        val repository = SimulationStateRepository()
        repository.onScopedStarted(SimulationScope.GLOBAL, route, 8f)
        repository.onScopedStarted("com.example.app_0", ruleRoute, 20f)

        repository.onScopedLocation("com.example.app_0", SimulatedPoint(
            latitude = 30.05, longitude = 120.05, altitude = 20.0,
            bearing = 90f, speed = 5.5f, progressPercent = 0.9f, distanceTraveled = 900.0
        ))

        assertEquals(0f, repository.scopedRuns.value[SimulationScope.GLOBAL]?.progressPercent ?: -1f, 0.0001f)
        assertEquals(0.9f, repository.scopedRuns.value["com.example.app_0"]?.progressPercent ?: 0f, 0.0001f)
    }
}
