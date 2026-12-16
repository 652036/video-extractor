package com.videoextractor.app.ui

import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.videoextractor.app.model.DownloadState

/**
 * Policy helpers for inline video preview accessibility behavior.
 */
object PreviewAccessibilityPolicy {
    const val DEFAULT_CONTROLLER_TIMEOUT_MS = 5000
    const val TOUCH_EXPLORATION_CONTROLLER_TIMEOUT_MS = 0

    fun controllerShowTimeoutMs(isTouchExplorationEnabled: Boolean): Int =
        if (isTouchExplorationEnabled) TOUCH_EXPLORATION_CONTROLLER_TIMEOUT_MS else DEFAULT_CONTROLLER_TIMEOUT_MS

    fun controllerHideOnTouch(isTouchExplorationEnabled: Boolean): Boolean =
        !isTouchExplorationEnabled

    fun playerImportantForAccessibility(hasPlaybackError: Boolean): Int =
        if (hasPlaybackError) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
}

/**
 * Tracks download progress milestones so TalkBack announces start, stage transitions,
 * and 25% progress buckets (25%, 50%, 75%, 100%) without flooding on every byte tick.
 */
internal class DownloadMilestoneTracker {
    companion object {
        const val MILESTONE_STEP_PERCENT = 25

        fun milestoneBucket(progress: Float): Int {
            if (progress < 0f) return -1
            val pct = (progress * 100f).toInt().coerceIn(0, 100)
            return (pct / MILESTONE_STEP_PERCENT) * MILESTONE_STEP_PERCENT
        }
    }

    private var lastStage: String? = null
    private var lastBucket: Int = -1
    private var lastAnnouncement: String = ""

    fun reset() {
        lastStage = null
        lastBucket = -1
        lastAnnouncement = ""
    }

    fun update(state: DownloadState.Downloading): String {
        val stage = state.stage.ifBlank { "下载中" }
        val bucket = milestoneBucket(state.progress)
        val stageChanged = lastStage != stage
        if (stageChanged) {
            lastStage = stage
            lastBucket = bucket
            lastAnnouncement = if (bucket >= MILESTONE_STEP_PERCENT) {
                "$stage $bucket%"
            } else {
                stage
            }
            return lastAnnouncement
        }
        if (bucket >= MILESTONE_STEP_PERCENT && bucket > lastBucket) {
            lastBucket = bucket
            lastAnnouncement = "$stage $bucket%"
        }
        return lastAnnouncement
    }
}

@Composable
fun LabeledOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier,
    contentDescription: String = label,
    minLines: Int = 1,
    maxLines: Int = Int.MAX_VALUE,
    shape: Shape = RoundedCornerShape(12.dp),
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            color = colors.onSurfaceVariant,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.clearAndSetSemantics {},
        )
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().semantics {
                this.contentDescription = contentDescription
            },
            minLines = minLines,
            maxLines = maxLines,
            placeholder = { Text(text = placeholder, color = colors.onSurfaceVariant, fontSize = 14.sp) },
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.surfaceContainer,
                unfocusedContainerColor = colors.surfaceContainer,
                focusedBorderColor = colors.primary,
                unfocusedBorderColor = colors.outline,
                focusedTextColor = colors.onSurface,
                unfocusedTextColor = colors.onSurface,
                cursorColor = colors.primary,
            ),
            shape = shape,
        )
    }
}

@Composable
fun LoadingActionButton(
    text: String,
    isLoading: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    loadingStateDescription: String = "正在处理中",
    shape: Shape = RoundedCornerShape(12.dp),
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    textColor: Color = MaterialTheme.colorScheme.onPrimary,
    border: BorderStroke? = null,
) {
    Button(
        onClick = onClick,
        enabled = enabled && !isLoading,
        modifier = modifier.semantics {
            contentDescription = text
            if (isLoading) {
                stateDescription = loadingStateDescription
            }
        },
        shape = shape,
        colors = colors,
        border = border,
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(18.dp)
                    .clearAndSetSemantics {},
                color = textColor,
                strokeWidth = 2.dp,
            )
        } else {
            Text(text, color = textColor, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun SectionHeading(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontSize: TextUnit = 16.sp,
    fontWeight: FontWeight = FontWeight.SemiBold,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier.semantics { heading() },
    )
}

@Composable
fun LiveStatusRegion(
    liveRegionMode: LiveRegionMode = LiveRegionMode.Polite,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.semantics {
            liveRegion = liveRegionMode
        },
        content = content,
    )
}

@Composable
fun AccessibleStatusText(
    text: String,
    modifier: Modifier = Modifier,
    liveRegionMode: LiveRegionMode = LiveRegionMode.Polite,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fontSize: TextUnit = 12.sp,
    fontWeight: FontWeight? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
) {
    Text(
        text = text,
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        lineHeight = lineHeight,
        modifier = modifier.semantics {
            liveRegion = liveRegionMode
        },
    )
}

@Composable
fun MountedLiveAnnouncer(
    announcement: String,
    modifier: Modifier = Modifier,
    liveRegionMode: LiveRegionMode = LiveRegionMode.Polite,
) {
    Box(
        modifier = modifier
            .size(1.dp)
            .semantics {
                liveRegion = liveRegionMode
                contentDescription = announcement
            },
    )
}

@Composable
fun AccessibleLinearProgress(
    progress: () -> Float,
    contentDescription: String,
    stateDescription: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
) {
    LinearProgressIndicator(
        progress = progress,
        modifier = modifier.semantics {
            this.contentDescription = contentDescription
            this.stateDescription = stateDescription
        },
        color = color,
        trackColor = trackColor,
    )
}

@Composable
fun AccessibleLinearProgress(
    contentDescription: String,
    stateDescription: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceVariant,
) {
    LinearProgressIndicator(
        modifier = modifier.semantics {
            this.contentDescription = contentDescription
            this.stateDescription = stateDescription
        },
        color = color,
        trackColor = trackColor,
    )
}

@Composable
fun AccessibleActionBanner(
    containerColor: Color,
    modifier: Modifier = Modifier,
    shape: Shape? = null,
    liveRegionMode: LiveRegionMode = LiveRegionMode.Polite,
    messageContent: @Composable ColumnScope.() -> Unit,
    actionContent: @Composable () -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (shape != null) Modifier.clip(shape) else Modifier)
            .background(containerColor)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        LiveStatusRegion(
            liveRegionMode = liveRegionMode,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
                .semantics(mergeDescendants = true) {},
        ) {
            Column(content = messageContent)
        }
        actionContent()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MergedChipGroup(
    contentDescription: String,
    modifier: Modifier = Modifier,
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(6.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(6.dp),
    content: @Composable FlowRowScope.() -> Unit,
) {
    FlowRow(
        modifier = modifier.clearAndSetSemantics {
            this.contentDescription = contentDescription
        },
        horizontalArrangement = horizontalArrangement,
        verticalArrangement = verticalArrangement,
        content = content,
    )
}

@Composable
fun StatusCard(
    title: String,
    message: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
    liveRegionMode: LiveRegionMode? = LiveRegionMode.Polite,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            val statusModifier = if (liveRegionMode != null) {
                Modifier.semantics {
                    liveRegion = liveRegionMode
                }
            } else {
                Modifier
            }
            Column(modifier = statusModifier) {
                SectionHeading(
                    text = title,
                    color = accentColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = message, color = colors.onSurface, fontSize = 13.sp, lineHeight = 19.sp)
            }
            if (actionLabel != null && onAction != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = onAction,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.primary),
                ) {
                    Icon(Icons.Default.Language, contentDescription = null, tint = colors.onPrimary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(actionLabel, color = colors.onPrimary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun DownloadStatusSection(
    downloadState: DownloadState,
    onOpenSaved: (String) -> Unit,
    modifier: Modifier = Modifier,
    notificationsEnabled: Boolean = true,
    onOpenNotificationSettings: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val milestoneTracker = remember { DownloadMilestoneTracker() }
    if (downloadState !is DownloadState.Downloading) {
        milestoneTracker.reset()
    }

    Column(modifier = modifier.fillMaxWidth()) {
        when (downloadState) {
            is DownloadState.Downloading -> {
                Spacer(modifier = Modifier.height(12.dp))
                val milestoneAnnouncement = milestoneTracker.update(downloadState)
                if (downloadState.progress >= 0f) {
                    val pct = (downloadState.progress * 100).toInt().coerceIn(0, 100)
                    AccessibleLinearProgress(
                        progress = { downloadState.progress },
                        contentDescription = "视频下载进度",
                        stateDescription = "$pct%",
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp)),
                        color = colors.primary,
                        trackColor = colors.surfaceVariant,
                    )
                } else {
                    AccessibleLinearProgress(
                        contentDescription = "视频下载进度",
                        stateDescription = downloadState.stage.ifBlank { "正在下载" },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp)),
                        color = colors.primary,
                        trackColor = colors.surfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                if (milestoneAnnouncement.isNotBlank()) {
                    AccessibleStatusText(
                        text = milestoneAnnouncement,
                        liveRegionMode = LiveRegionMode.Polite,
                        color = colors.primary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                val pctText = if (downloadState.progress >= 0f) "${(downloadState.progress * 100).toInt()}%" else ""
                val speedText = if (downloadState.speedBytesPerSec > 0L) " · ${formatSpeed(downloadState.speedBytesPerSec)}" else ""
                val sizeText = if (downloadState.totalBytes > 0L) {
                    "${formatBytes(downloadState.bytesRead)} / ${formatBytes(downloadState.totalBytes)}"
                } else {
                    "已下载 ${formatBytes(downloadState.bytesRead)}"
                }
                Text(
                    text = "${downloadState.stage} $pctText · $sizeText$speedText",
                    color = colors.primary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 2.dp),
                )
                if (notificationsEnabled) {
                    Text(
                        text = "已开启前台保活服务：切到后台或锁屏仍会继续下载，通知栏可随时查看或取消",
                        color = colors.onSurfaceVariant,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                } else {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.tertiaryContainer)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AccessibleStatusText(
                            text = "部分或全部下载通知已关闭，请在本页面查看进度、结果或取消下载",
                            liveRegionMode = LiveRegionMode.Polite,
                            color = colors.onTertiaryContainer,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (onOpenNotificationSettings != null) {
                            TextButton(
                                onClick = onOpenNotificationSettings,
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = colors.onTertiaryContainer,
                                ),
                            ) {
                                Text("去开启通知", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            is DownloadState.Saved -> {
                Spacer(modifier = Modifier.height(10.dp))
                AccessibleActionBanner(
                    containerColor = colors.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    liveRegionMode = LiveRegionMode.Polite,
                    messageContent = {
                        Text(
                            "已保存到相册 (Movies/VideoExtractor)",
                            color = colors.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            downloadState.displayName,
                            color = colors.onSurfaceVariant,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    actionContent = {
                        TextButton(onClick = { onOpenSaved(downloadState.uriString) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null, tint = colors.primary, modifier = Modifier.size(16.dp))
                            Text("打开", color = colors.primary)
                        }
                    },
                )
            }

            is DownloadState.Failed -> {
                Spacer(modifier = Modifier.height(10.dp))
                AccessibleStatusText(
                    text = downloadState.error,
                    liveRegionMode = LiveRegionMode.Assertive,
                    color = colors.error,
                    fontSize = 12.sp,
                )
            }

            is DownloadState.Cancelled -> {
                Spacer(modifier = Modifier.height(10.dp))
                AccessibleStatusText(
                    text = downloadState.message,
                    liveRegionMode = LiveRegionMode.Polite,
                    color = colors.tertiary,
                    fontSize = 12.sp,
                )
            }

            DownloadState.Idle -> Unit
        }
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
    return "%.1f MB".format(bytes / 1024.0 / 1024.0)
}

internal fun formatSpeed(bps: Long): String {
    if (bps < 1024) return "$bps B/s"
    if (bps < 1024 * 1024) return "%.0f KB/s".format(bps / 1024.0)
    return "%.1f MB/s".format(bps / 1024.0 / 1024.0)
}
