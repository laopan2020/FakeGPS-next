package com.mockrun.app.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HookChannelPrefsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `default is provider`() {
        assertEquals(HookChannel.PROVIDER, HookChannelPrefs.get(context))
    }

    @Test
    fun `legacy auto is migrated to provider`() {
        context.getSharedPreferences("fake_gps_hook_channel_prefs", Context.MODE_PRIVATE)
            .edit().putString("hook_channel", HookChannel.AUTO.name).commit()
        assertEquals(HookChannel.PROVIDER, HookChannelPrefs.get(context))
    }

    @Test
    fun `manual lsposed is preserved`() {
        HookChannelPrefs.set(context, HookChannel.LSPOSED)
        assertEquals(HookChannel.LSPOSED, HookChannelPrefs.get(context))
    }

    @Test
    fun `manual lspatch is preserved`() {
        HookChannelPrefs.set(context, HookChannel.LSPATCH)
        assertEquals(HookChannel.LSPATCH, HookChannelPrefs.get(context))
    }

    @Test
    fun `cycle never returns auto`() {
        assertEquals(HookChannel.LSPOSED, HookChannelPrefs.next(HookChannel.PROVIDER))
        assertEquals(HookChannel.LSPATCH, HookChannelPrefs.next(HookChannel.LSPOSED))
        assertEquals(HookChannel.PROVIDER, HookChannelPrefs.next(HookChannel.LSPATCH))
        assertEquals(HookChannel.LSPOSED, HookChannelPrefs.next(HookChannel.AUTO))
    }

    @Test
    fun `lspatch is a framework layer channel but does not require a live framework`() {
        // 发布配置：LSPatch 也要发布（走 Provider 内存态），否则 hook 拿不到坐标
        HookChannelPrefs.set(context, HookChannel.LSPATCH)
        assertEquals(true, HookChannelPrefs.shouldPublishHookConfig(context))
        // 可用判定：LSPatch 没有全局框架可探测，用户显式选择即视为可用
        assertEquals(true, HookChannelPrefs.isHookChannelUsable(context, lsposedAlive = false))
        assertEquals(true, HookChannelPrefs.isLspatch(context))
        // Provider 通道不该被 LSPatch 的宽松判定带跑
        HookChannelPrefs.set(context, HookChannel.PROVIDER)
        assertEquals(false, HookChannelPrefs.isHookChannelUsable(context, lsposedAlive = true))
    }
}
