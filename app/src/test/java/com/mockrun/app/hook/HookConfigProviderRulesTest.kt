package com.mockrun.app.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 导出 Provider 的分流规则必须按调用方裁剪。 */
@RunWith(RobolectricTestRunner::class)
class HookConfigProviderRulesTest {

    private val provider = HookConfigProvider()

    private val json = """
        [
          {"packageName":"com.example.self","userId":0,"latitude":39.9,"longitude":116.4,"mode":"STATIONARY","isEnabled":true},
          {"packageName":"com.example.other","userId":0,"latitude":31.2,"longitude":121.5,"mode":"STATIONARY","isEnabled":true},
          {"packageName":"com.example.self","userId":999,"latitude":30.0,"longitude":120.0,"mode":"STATIONARY","isEnabled":true}
        ]
    """.trimIndent()

    @Test
    fun `untrusted caller sees only its own package and user`() {
        val out = provider.filterMultiTargetRules(json, setOf("com.example.self"), 0)
        assertTrue(out.contains("com.example.self"))
        assertTrue(out.contains("39.9"))
        assertFalse(out.contains("com.example.other"))
        assertFalse(out.contains("121.5"))
        assertFalse(out.contains("120.0"))
        assertEquals(1, com.google.gson.JsonParser.parseString(out).asJsonArray.size())
    }

    @Test
    fun `no package match returns empty json`() {
        assertEquals("[]", provider.filterMultiTargetRules(json, setOf("com.example.unknown"), 0))
        assertEquals("[]", provider.filterMultiTargetRules(json, emptySet(), 0))
    }

    @Test
    fun `work profile caller gets only its user rule`() {
        val out = provider.filterMultiTargetRules(json, setOf("com.example.self"), 999)
        assertTrue(out.contains("120.0"))
        assertFalse(out.contains("39.9"))
    }

    @Test
    fun `malformed json never leaks the original payload`() {
        assertEquals("[]", provider.filterMultiTargetRules("{not json", setOf("com.example.self"), 0))
    }

    // ---- LSPatch 实时坐标通道的访问控制 ----

    @Test
    fun `live location is readable when the caller has an enabled rule`() {
        assertTrue(provider.canCallerReadLive(setOf("com.example.self"), 0, json))
    }

    @Test
    fun `apps without a rule fall back to the global simulation`() {
        // 用户语义：没做这条分流，说明它应该跟随全局；不能像旧实现那样一律拒绝，
        // 否则「只添加了 A 的分流」会让 B 的全局定位完全失效。
        assertTrue(provider.canCallerReadLive(setOf("com.example.unknown"), 0, json))
        assertFalse("没有包名就不能读", provider.canCallerReadLive(emptySet(), 0, json))
    }

    @Test
    fun `paused rules fall back to the global simulation`() {
        // 暂停不是「排除」：它只是不参与分流，所以要回退全局，仍然能读实时坐标；
        // 真正的排除手段是 REAL_PASSTHROUGH。
        val disabled = """[{"packageName":"com.example.self","userId":0,"isEnabled":false}]"""
        assertTrue(provider.canCallerReadLive(setOf("com.example.self"), 0, disabled))
        val passThrough = """[{"packageName":"com.example.self","userId":0,"mode":"REAL_PASSTHROUGH"}]"""
        assertFalse(provider.canCallerReadLive(setOf("com.example.self"), 0, passThrough))
    }

    @Test
    fun `live location respects the work profile user`() {
        // 主用户规则不应该让分身实例（userId=999）拿到数据，反过来也一样。
        assertTrue(provider.canCallerReadLive(setOf("com.example.self"), 999, json))
        val onlyMainUser = """[{"packageName":"com.example.self","userId":0}]"""
        assertTrue("分身没有自己的规则时回退全局", provider.canCallerReadLive(setOf("com.example.self"), 999, onlyMainUser))
    }

    @Test
    fun `empty rule set means global mode and is readable`() {
        assertTrue(provider.canCallerReadLive(setOf("com.example.self"), 0, ""))
        assertTrue(provider.canCallerReadLive(setOf("com.example.self"), 0, "[]"))
    }
}
