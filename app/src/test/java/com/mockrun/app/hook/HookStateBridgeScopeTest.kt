package com.mockrun.app.hook

import com.mockrun.app.core.location.SimulationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分范围实时坐标的发布语义。
 *
 * 这三条规则决定了「全局与分流各跑各的路线」在 hook 侧是否成立：
 *   1. 分流范围只回自己那份快照，**绝不**回落到全局（否则分流优先级失效）；
 *   2. 全局范围由单值字段镜像而来，旧通道（setprop / Settings.Global）继续可用；
 *   3. 分流范围才有资格进 scoped JSON，全局不进（它走单值通道）。
 */
class HookStateBridgeScopeTest {

    private val ruleKey = "com.example.app_0"

    @Test
    fun `a diversion scope never falls back to the global snapshot`() {
        HookStateBridge.clearAllScopeFeeds()
        HookStateBridge.update(null, true, 31.2, 121.5, scope = SimulationScope.GLOBAL)

        assertNotNull("全局快照必须可见", HookStateBridge.feedFor(SimulationScope.GLOBAL))
        assertNull(
            "没有自己路线的分流不能拿到全局坐标",
            HookStateBridge.feedFor(ruleKey)
        )
    }

    @Test
    fun `each scope keeps its own coordinates`() {
        HookStateBridge.clearAllScopeFeeds()
        HookStateBridge.update(null, true, 31.2, 121.5, scope = SimulationScope.GLOBAL, moving = true)
        HookStateBridge.update(null, true, 30.1, 120.1, scope = ruleKey, moving = true)

        assertEquals(31.2, HookStateBridge.feedFor(SimulationScope.GLOBAL)?.latitude ?: 0.0, 0.0001)
        assertEquals(30.1, HookStateBridge.feedFor(ruleKey)?.latitude ?: 0.0, 0.0001)
        assertTrue(HookStateBridge.feedFor(ruleKey)?.moving == true)
    }

    @Test
    fun `scoped json only carries diversion scopes`() {
        HookStateBridge.clearAllScopeFeeds()
        HookStateBridge.update(null, true, 31.2, 121.5, scope = SimulationScope.GLOBAL, moving = true)
        HookStateBridge.update(null, true, 30.1, 120.1, scope = ruleKey, moving = true)

        val json = HookStateBridge.scopedFeedsJson()
        assertTrue("分流范围必须落盘", json.contains(ruleKey))
        assertTrue("坐标要一起写进去", json.contains("30.1"))
        assertTrue("全局不写进分范围 JSON", !json.contains("\"\":"))

        HookStateBridge.clearScopeFeed(ruleKey)
        assertTrue("清掉后不能再有残留", HookStateBridge.scopedFeedsJson().isEmpty())
        HookStateBridge.clearAllScopeFeeds()
    }
}
