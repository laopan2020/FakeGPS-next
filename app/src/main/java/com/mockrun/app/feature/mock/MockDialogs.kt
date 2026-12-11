package com.mockrun.app.feature.mock

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mockrun.app.core.designsystem.AppSelectionColors
import com.mockrun.app.core.designsystem.AppSelectionPalette
import com.mockrun.app.core.designsystem.AppSemanticColors
import com.mockrun.app.core.designsystem.AppShapes
import com.mockrun.app.core.designsystem.GlassDialogWindowEffect
import com.mockrun.app.core.designsystem.LocalLiquidGlassEnabled
import com.mockrun.app.core.designsystem.minTouchTarget
import com.mockrun.app.core.location.RootSuBridge
import com.mockrun.app.util.logFailure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Material 3 guide dialog: 防闪回与使用指南
 */
@Composable
fun UsageGuideDialog(
    onDismissRequest: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = "防闪回与使用指南",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column {
                    Text(
                        "【LSPosed 勾选「系统框架」+ 目标应用】",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "请在 LSPosed 作用域中勾选【系统框架 (Android 系统)】、【系统定位服务】（如 com.android.location.fused / com.xiaomi.location.fused / com.oplus.location，按设备实际存在的选）；如果要对某个目标应用生效（位置分流、Mock 隐藏、步频/计步），还必须把该目标应用本身也勾选。只勾系统框架时，OEM fused 链路和目标应用侧可能仍读真实值或收不到合成传感器。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column {
                    Text(
                        "【彻底关闭 Wi-Fi 与蓝牙硬件扫描】",
                        style = MaterialTheme.typography.titleMedium,
                        color = AppSemanticColors.current.warning
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "高版本系统即使关闭 Wi-Fi，仍会允许周边基站与探针进行后台硬件定位扫描。请前往系统【设置 - 定位服务 - 提高精确度】，彻底关闭「Wi-Fi 扫描」和「蓝牙扫描」。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column {
                    Text(
                        "【电池优化与后台运行无限制】",
                        style = MaterialTheme.typography.titleMedium,
                        color = AppSemanticColors.current.success
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "请将本应用及目标软件加入电池白名单（无限制后台运行），并在最近任务视图中对本应用执行「应用加锁」，防止底层前台服务被系统杀后台导致复位。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(
                    "我知道了",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    )
}

/**
 * 微信显示真实位置排查指南弹窗
 */
@Composable
fun WeChatTroubleshootDialog(
    context: Context,
    rootBridge: RootSuBridge,
    isRootMode: Boolean,
    isRootAvailable: Boolean,
    onDismissRequest: () -> Unit
) {
    // 自持作用域，不使用调用方传入的 CoroutineScope。
    //
    // 原实现接收调用方的 scope（LocationMockScreen 的 rememberCoroutineScope），
    // 于是在这里启动的 root 探测与 disableWifiBluetoothScan 属于调用方生命周期：
    // 关闭弹窗不会取消任务（su 命令照跑、Toast 照弹），
    // 而调用方销毁时又会在 settings put 序列中途取消它。
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = "微信显示真实位置排查指南",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = AppSemanticColors.current.warningContainer,
                    contentColor = AppSemanticColors.current.onWarningContainer
                ) {
                    Text(
                        text = "原理说明：微信内嵌腾讯定位 SDK。即便模拟了 GPS，微信默认仍会在后台扫描您周边的 Wi-Fi 路由器 MAC 地址（BSSID）上报给腾讯服务器反查真实经纬度；若检测到 Mock 标记则会直接舍弃 GPS 回退到 Wi-Fi 定位。",
                        style = MaterialTheme.typography.bodySmall,
                        color = AppSemanticColors.current.onWarningContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }

                Column {
                    Text("处理方式（Root 功能）", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.tertiary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "点击下方按钮将关闭 WLAN 始终扫描、蓝牙始终扫描，并直接关闭 Wi-Fi 与蓝牙射频，让微信 / 打卡软件无法通过周边路由器 MAC 或蓝牙信标反查真实经纬度。\n" +
                        "未获取 Root 时，按钮会跳转到系统定位设置，请手动关闭「WLAN 扫描」与「蓝牙扫描」开关。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = {
                        scope.launch {
                            if (isRootMode && rootBridge.isRootAvailable()) {
                                // 已授权的 su 序列必须跑完，中途取消会留下
                                // 「设置写了一半」的状态。用 NonCancellable 保护。
                                val ok = withContext(NonCancellable) {
                                    rootBridge.disableWifiBluetoothScan()
                                }
                                if (ok) {
                                    Toast.makeText(context, "已关闭蓝牙 / Wi-Fi 与背景扫描", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "Root 命令执行失败，请检查授权", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                                }.logFailure("LocationMockScreen", "open location settings").onFailure {
                                    Toast.makeText(context, "请在系统设置中关闭 WLAN 扫描 / 蓝牙扫描", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text(
                        if (isRootMode && isRootAvailable) "一键关闭蓝牙 / Wi-Fi 与背景扫描" else "去系统设置关闭扫描开关",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(
                    "我知道了",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    )
}

/**
 * 后台保活与防掉进程操作指南弹窗
 */
@Composable
fun KeepAliveGuideDialog(
    context: Context,
    isIgnoringBattery: Boolean,
    onDismissRequest: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text(
                text = "后台保活与防掉进程指南",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column {
                    Text("1. 忽略电池激进优化 (必须)", style = MaterialTheme.typography.titleMedium, color = AppSemanticColors.current.success)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "系统低电量或熄屏时会冻结未加白名单的后台进程，导致虚拟定位掉线闪回。点击下方快速加入白名单。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = {
                            com.mockrun.app.core.location.KeepAliveHelper.requestIgnoreBatteryOptimization(context)
                        },
                        colors = if (isIgnoringBattery) {
                            ButtonDefaults.buttonColors(
                                containerColor = AppSemanticColors.current.success,
                                contentColor = AppSemanticColors.current.onSuccess
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                    ) {
                        Text(
                            if (isIgnoringBattery) "✓ 已加入电池优化白名单" else "前往设置电池白名单 (无限制)",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 2
                        )
                    }
                }

                Column {
                    Text("2. 多任务视图锁定应用 (关键)", style = MaterialTheme.typography.titleMedium, color = AppSemanticColors.current.warning)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "• 从屏幕底部上滑悬停进入「最近任务 (多任务卡片)」视图\n" +
                        "• 长按本应用卡片（或下滑卡片），点击「加锁 (锁定图标)」\n" +
                        "• 锁定后「一键清理后台」时不会误杀虚拟定位常驻服务",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column {
                    Text("3. 自启动与后台关联启动", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(3.dp))
                    Text(
                        "在小米/OPPO/vivo/华为等国内深度定制系统中，请在【系统设置 - 应用管理 - 自启动管理】中允许本应用「允许后台自启动」和「允许关联启动」。",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(
                    "我知道了",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    )
}

/**
 * 注入通道选择器。
 *
 * 视觉规格对齐 [PermissionGuideDialog]：液态玻璃下用半透明 surfaceContainerHigh、
 * sheet 圆角、零 tonal elevation，并启用窗口背景模糊；三行选项用应用自己的
 * 选中色（浅色下 primary + 2dp 描边，深色下 primaryContainer），不再使用
 * Material 默认的 RadioButton 灰底，避免与整体主题脱节。
 *
 * 之所以从「点一下循环切换」改成弹窗：三个通道的适用场景完全不同
 * （Provider / LSPosed / LSPatch），循环切换时用户看不到全貌，也容易切过头。
 */
@Composable
fun HookChannelPickerDialog(
    current: com.mockrun.app.util.HookChannel,
    onSelect: (com.mockrun.app.util.HookChannel) -> Unit,
    onDismissRequest: () -> Unit
) {
    val isLiquidGlass = LocalLiquidGlassEnabled.current
    val selection = AppSelectionColors.current

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        containerColor = if (isLiquidGlass) {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        tonalElevation = 0.dp,
        shape = AppShapes.sheet,
        title = {
            Column {
                GlassDialogWindowEffect(isLiquidGlass)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "注入通道",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismissRequest) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "关闭",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HookChannelOption(
                    channel = com.mockrun.app.util.HookChannel.PROVIDER,
                    current = current,
                    title = "系统 MockProvider",
                    subtitle = "兼容性最好；需在开发者选项把本应用设为模拟位置应用",
                    selection = selection,
                    onSelect = onSelect
                )
                HookChannelOption(
                    channel = com.mockrun.app.util.HookChannel.LSPOSED,
                    current = current,
                    title = "LSPosed",
                    subtitle = "需 Root + LSPosed，并在作用域勾选系统框架；可做系统级全局改写",
                    selection = selection,
                    onSelect = onSelect
                )
                HookChannelOption(
                    channel = com.mockrun.app.util.HookChannel.LSPATCH,
                    current = current,
                    title = "LSPatch",
                    subtitle = "免 Root：用 LSPatch 把本模块注入目标应用；支持全局与分流范围的路线/摇杆",
                    selection = selection,
                    onSelect = onSelect
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismissRequest,
                modifier = Modifier.minTouchTarget()
            ) {
                Text(
                    "取消",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

@Composable
private fun HookChannelOption(
    channel: com.mockrun.app.util.HookChannel,
    current: com.mockrun.app.util.HookChannel,
    title: String,
    subtitle: String,
    selection: AppSelectionPalette,
    onSelect: (com.mockrun.app.util.HookChannel) -> Unit
) {
    val selected = channel == current
    Surface(
        shape = AppShapes.panel,
        color = if (selected) selection.primaryContainer else selection.unselectedContainer,
        contentColor = if (selected) selection.onPrimaryContainer else selection.unselectedContent,
        border = BorderStroke(
            width = if (selected) selection.selectedBorderWidth else 1.dp,
            color = if (selected) selection.selectedOutline else selection.unselectedOutline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect(channel) }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) selection.onPrimaryContainer else selection.unselectedContent
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        selection.onPrimaryContainer.copy(alpha = 0.82f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            if (selected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "已选中",
                    tint = selection.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
