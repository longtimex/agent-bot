package com.agentbot.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentbot.app.ui.theme.AppSpacing
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary
import kotlinx.coroutines.delay

/**
 * Collapsible live browser Picture-in-Picture (PiP) card inside ChatScreen so the user can watch
 * the Agent navigate/click in real time and jump in to take over login/CAPTCHA in one tap.
 */
@Composable
internal fun BrowserMiniPipHost(vm: AppViewModel) {
    LaunchedEffect(vm.hasLiveTask, vm.configured) {
        while (vm.hasLiveTask && vm.configured) {
            vm.probeBrowserForChatPip()
            delay(3_500)
        }
    }

    if (!vm.browserPipVisible) return
    val session = vm.browserSession ?: return
    val frame = vm.browserFrame
    val expanded = vm.browserPipExpanded
    val isAgentDriving = session.control == "agent"
    val headline = session.title?.takeIf { it.isNotBlank() } ?: session.url ?: "远程浏览器已开启"
    val statusNote = when {
        session.lastAction != null && session.lastAction.actor == "agent" -> "🤖 ${session.lastAction.summary}"
        isAgentDriving -> "🤖 AI 正在控制浏览器"
        else -> "👤 当前由你控制"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.screen, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = SurfaceHigh,
        tonalElevation = 3.dp,
    ) {
        if (!expanded) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { vm.openBrowserFromPip() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$statusNote · $headline",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                QuietButton(text = "展开画面", onClick = { vm.toggleBrowserPipExpanded() })
                QuietButton(text = "×", onClick = { vm.dismissBrowserPip() })
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(72.dp)
                        .height(96.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { vm.openBrowserFromPip() },
                    contentAlignment = Alignment.Center,
                ) {
                    if (frame != null) {
                        Image(
                            bitmap = frame,
                            contentDescription = "浏览器实时小窗",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Text("加载中", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PrimaryButton(text = "放大操作", onClick = { vm.openBrowserFromPip() })
                        if (isAgentDriving) {
                            QuietButton(
                                text = "接管",
                                onClick = {
                                    vm.takeBrowserControl()
                                    vm.openBrowserFromPip()
                                },
                            )
                        }
                        QuietButton(text = "收起", onClick = { vm.toggleBrowserPipExpanded() })
                        QuietButton(text = "×", onClick = { vm.dismissBrowserPip() })
                    }
                }
            }
        }
    }
}
