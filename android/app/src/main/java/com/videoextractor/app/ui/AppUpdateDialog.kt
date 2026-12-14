package com.videoextractor.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.videoextractor.app.BuildConfig
import com.videoextractor.app.core.GitHubAppUpdates

@Composable
internal fun AppUpdateDialog(
    state: AppUpdateState,
    onDismiss: () -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val currentVersion = "当前版本 v${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）"
    val message = when (state) {
        AppUpdateState.Idle -> return
        AppUpdateState.Checking -> "正在检查 GitHub 上的最新版本…"
        AppUpdateState.UpToDate -> "$currentVersion，已是最新版。"
        AppUpdateState.Unavailable -> "暂时无法检查更新。请检查网络，或打开 GitHub 发布页。"
        is AppUpdateState.Available -> {
            val build = state.update.versionCode?.let { "（$it）" }.orEmpty()
            "$currentVersion。可下载新版 v${state.update.versionName}$build。"
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("检查更新") },
        text = { Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) },
        confirmButton = {
            when (state) {
                is AppUpdateState.Available -> TextButton(onClick = { onOpenLink(state.update.downloadUrl) }) {
                    Text("下载更新")
                }
                AppUpdateState.Unavailable -> TextButton(onClick = { onOpenLink(GitHubAppUpdates.RELEASES_URL) }) {
                    Text("查看发布页")
                }
                else -> TextButton(onClick = onDismiss) {
                    Text(if (state == AppUpdateState.Checking) "取消" else "确定")
                }
            }
        },
        dismissButton = if (state is AppUpdateState.Available || state == AppUpdateState.Unavailable) {
            { TextButton(onClick = onDismiss) { Text("关闭") } }
        } else {
            null
        },
    )
}
