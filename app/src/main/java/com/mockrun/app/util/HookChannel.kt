package com.mockrun.app.util

import android.content.Context

/**
 * 注入通道 —— 与 [InjectionMode] **正交**的第二个维度。
 *
 * [InjectionMode] 回答的是「怎么拿到注入许可」（要不要 su、要不要 appops）；
 * 本枚举回答的是「hook 走哪条路送到目标进程」。两者可以自由组合：
 *
 * | | PROVIDER | LSPOSED | LSPATCH |
 * | :--- | :--- | :--- | :--- |
 * | ROOT | 只用系统 MockProvider（su 仅用于授权/清残渣） | 框架层改写（system_server + 作用域应用） | 目标应用进程内改写（模块被嵌进目标 APK） |
 * | NO_ROOT | 经典免 Root 用法 | 免 Root 也能用框架层改写 | **免 Root 的推荐路径** |
 *
 * 为什么 LSPatch 单独成一个通道、而不是复用 LSPOSED：
 * 1. **成功判据不同。** LSPosed 是全局框架，模块要在 system_server 里活着；LSPatch 是
 *    逐应用打包，模块只存在于被注入的那个应用进程里，本机（FakeGPS 自身）永远检测不到
 *    `isModuleActive()`，也不会有 system_server 心跳。用 LSPosed 的存活性判据去要求
 *    LSPatch，结果必然是「永远显示未激活、模拟起不来」。
 * 2. **配置下发方式不同。** LSPosed 靠 setprop / /data 文件（都要 su）；LSPatch 免 Root，
 *    只能走 ContentProvider 实时读取（见 HookConfigProvider.getLiveLocation）。
 * 3. **停机清理不同。** LSPatch 不写任何全局可读的坐标残留，停止时只需清内存态。
 *
 * 预留扩展位：将来若加入 root 直注（不需要 LSPosed 的自有装载器），在这里追加一个值即可，
 * 状态判定/清理/文案统一由 [com.mockrun.app.hook.HookChannelStatus] 处理。
 */
enum class HookChannel {
    /**
     * 旧版本的“自动优先 LSPosed”值，仅用于读取老配置。
     *
     * 2.4.5 起不再暴露、不再自动优先；读到 AUTO 时一律按 [PROVIDER] 处理。
     * 很多设备上 LSPosed 实际不生效，不能让它成为默认路径。
     */
    AUTO,

    /** 只用框架层改写。选了它但模块没激活时，状态判定会**显式报警**，而不是假装生效。 */
    LSPOSED,

    /**
     * LSPatch：模块被嵌进目标应用 APK，在目标进程内直接改写定位 API。
     *
     * 免 Root、无需 LSPosed 管理器；代价是**没有 system_server 侧改写**，
     * 只能覆盖被 LSPatch 注入过的应用。路线模拟与悬浮摇杆的实时坐标通过
     * ContentProvider 逐 tick 同步给目标进程，因此同样生效。
     */
    LSPATCH,

    /** 只用系统 MockProvider。此通道下不再向 hook 发布任何配置（不写 setprop / 不写 root 文件）。 */
    PROVIDER
}

object HookChannelPrefs {

    private const val PREFS_NAME = "fake_gps_hook_channel_prefs"
    private const val KEY_CHANNEL = "hook_channel"

    fun get(context: Context): HookChannel {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CHANNEL, null)
        // 默认 Provider；旧 AUTO 也迁移到 Provider，避免老用户继续走无效的 LSP。
        if (raw == null || raw == HookChannel.AUTO.name) return HookChannel.PROVIDER
        return HookChannel.values().firstOrNull { it.name == raw && it != HookChannel.AUTO }
            ?: HookChannel.PROVIDER
    }

    fun set(context: Context, channel: HookChannel) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CHANNEL, channel.name)
            .apply()
    }

    /** UI 循环切换：PROVIDER（默认）→ LSPOSED → LSPATCH → PROVIDER。 */
    fun next(current: HookChannel): HookChannel = when (current) {
        HookChannel.PROVIDER, HookChannel.AUTO -> HookChannel.LSPOSED
        HookChannel.LSPOSED -> HookChannel.LSPATCH
        HookChannel.LSPATCH -> HookChannel.PROVIDER
    }

    /** 便于 UI 展示的短标签。 */
    fun shortLabel(channel: HookChannel): String = when (channel) {
        HookChannel.LSPOSED -> "LSPosed"
        HookChannel.LSPATCH -> "LSPatch"
        HookChannel.PROVIDER, HookChannel.AUTO -> "Provider"
    }

    /** 便于 UI 展示的一句话说明。 */
    fun describe(channel: HookChannel): String = when (channel) {
        HookChannel.LSPOSED ->
            "LSPosed 框架层（高级/实验）：需已激活并勾选系统框架；部分设备可能无效"
        HookChannel.LSPATCH ->
            "LSPatch 免 Root 注入：模块被嵌进目标应用，无需 LSPosed；路线与摇杆实时同步"
        HookChannel.PROVIDER, HookChannel.AUTO ->
            "系统 MockProvider（默认）：兼容性最好；不向 hook 发布配置，无坐标残留"
    }

    /**
     * 是否属于「框架层改写」这一类通道（都要把坐标发布给 hook）。
     *
     * 注意：LSPatch 与 LSPosed 的发布方式不同 —— LSPosed 走 setprop / /data 文件，
     * LSPatch 只依赖 ContentProvider（免 Root），但**两者都需要应用侧保持发布状态**。
     */
    fun isFrameworkLayer(channel: HookChannel): Boolean =
        channel == HookChannel.LSPOSED || channel == HookChannel.LSPATCH

    /** 当前是否 LSPatch 通道。目标进程内的模块用同一判据决定是否走实时 IPC。 */
    fun isLspatch(context: Context): Boolean = get(context) == HookChannel.LSPATCH

    /**
     * 是否需要把伪造坐标发布给 hook（SystemProperties + /data 文件 + Settings.Global）。
     *
     * PROVIDER 通道没有任何消费者：写了只会变成**可被任何进程读到**的坐标残留
     * （`getprop debug.fakegps.lat` 全局可读），所以直接不写。
     */
    fun shouldPublishHookConfig(context: Context): Boolean = isFrameworkLayer(get(context))

    /**
     * hook 通道是否能真正接管。
     *
     * 门禁（PermissionCoordinator）和注册（MockLocationEngine.register）都按它判断，
     * 而不是"有没有 root / 有没有在开发者选项里勾选"——因为框架通道既不用
     * `addTestProvider` 也不需要 appops `android:mock_location`。
     *
     * LSPATCH 与 LSPOSED 的关键差别：LSPatch 没有全局框架可探测，模块只存在于被注入的
     * 目标应用里，本机必然检测不到激活状态。用户显式选择该通道即视为可用（否则永远不可用）。
     *
     * 刻意不校验"配置是否已发布"：门禁发生在发布之前，那时还没有配置。
     * 发布是否成功由 HookChannelStatus 的 hookConfigActive 单独反映。
     */
    fun isHookChannelUsable(context: Context, lsposedAlive: Boolean): Boolean = when (get(context)) {
        HookChannel.LSPOSED -> lsposedAlive
        HookChannel.LSPATCH -> true
        HookChannel.PROVIDER, HookChannel.AUTO -> false
    }
}