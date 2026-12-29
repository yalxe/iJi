package com.iji.app.lansync

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.iji.app.MainViewModel
import com.iji.app.ui.components.IjiDialog
import com.iji.app.ui.components.IjiSettingSwitch
import com.iji.app.ui.components.IjiTextAction
import com.iji.app.ui.theme.AppleRed
import com.iji.app.ui.theme.MiuixPrimary
import com.iji.app.ui.theme.TextSecondary
import kotlinx.coroutines.launch

/**
 * 电脑中枢局域网双向同步弹窗（独立于原版设置页，最小侵入维护）。
 */
@Composable
fun LanSyncDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    viewModel: MainViewModel,
    onMessage: (String) -> Unit,
) {
    if (!show) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf(LanSyncManager.loadConfig(context)) }
    var hostInput by remember { mutableStateOf(cfg.host) }
    var pairCodeInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf("") }

    fun refreshCfg() {
        cfg = LanSyncManager.loadConfig(context)
        if (hostInput.isBlank() && cfg.host.isNotBlank()) hostInput = cfg.host
    }

    IjiDialog(
        show = show,
        onDismissRequest = { if (busy == null) onDismiss() },
        title = "电脑中枢双向同步",
        summary = if (cfg.paired) {
            "已配对（${cfg.host.ifBlank { "自动发现" }}）· 上次同步：${cfg.lastSyncAt.ifBlank { "尚未同步" }}"
        } else {
            "打开电脑「1_账单清洗与对账.bat」，输入黑窗口里的 6 位配对码即可免线双向同步"
        },
        dismissText = "关闭",
        confirmText = if (cfg.paired) (busy ?: "立即双向同步") else (busy ?: "配对并同步"),
        confirmEnabled = busy == null,
        onConfirm = {
            if (busy != null) return@IjiDialog
            scope.launch {
                if (!cfg.paired) {
                    busy = "配对中…"
                    statusText = ""
                    val r = LanSyncManager.pairWithComputer(context, pairCodeInput, hostInput)
                    if (r.isFailure) {
                        busy = null
                        statusText = r.exceptionOrNull()?.message ?: "配对失败"
                        return@launch
                    }
                    refreshCfg()
                    pairCodeInput = ""
                }
                busy = "同步中…"
                val out = LanSyncManager.syncNow(context, viewModel, manualHost = hostInput, silent = false)
                busy = null
                refreshCfg()
                if (out.success) {
                    onMessage(out.message)
                    onDismiss()
                } else {
                    statusText = out.message
                }
            }
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!cfg.paired) {
                LanInputBox(
                    label = "6 位一次性配对码（必填）",
                    value = pairCodeInput,
                    placeholder = "见电脑黑窗口提示",
                    onValueChange = { pairCodeInput = it },
                )
            }

            LanInputBox(
                label = "电脑局域网 IP（留空则自动发现，换热点可不填）",
                value = hostInput,
                placeholder = "例如 10.122.231.76（可留空）",
                onValueChange = { hostInput = it },
            )

            if (cfg.paired) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "打开 App 时自动静默同步",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "在同 Wi-Fi / 热点且电脑开机时自动完成双向合并",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                        )
                    }
                    IjiSettingSwitch(
                        checked = cfg.autoOnLaunch,
                        onCheckedChange = { on ->
                            LanSyncManager.setAutoOnLaunch(context, on)
                            refreshCfg()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    IjiTextAction(
                        text = "解除配对",
                        color = AppleRed,
                        onClick = {
                            LanSyncManager.clearPairing(context)
                            refreshCfg()
                            statusText = "已清除本机同步密钥，可重新配对"
                        },
                    )
                }
            }

            if (statusText.isNotBlank()) {
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppleRed,
                )
            }
        }
    }
}

@Composable
private fun LanInputBox(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary,
        )
        Spacer(Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary.copy(alpha = 0.7f),
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 15.sp,
                ),
                cursorBrush = SolidColor(MiuixPrimary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
