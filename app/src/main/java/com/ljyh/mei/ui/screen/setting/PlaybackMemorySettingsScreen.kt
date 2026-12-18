package com.ljyh.mei.ui.screen.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ljyh.mei.ui.component.glass.MeiPinnedLazyPage
import com.ljyh.mei.ui.component.layout.meiPageGutter
import com.ljyh.mei.ui.local.LocalNavController
import com.ljyh.mei.ui.local.LocalPlayerAwareWindowInsets
import com.ljyh.mei.ui.screen.setting.component.PreferenceEntry
import com.ljyh.mei.ui.screen.setting.component.PreferenceSection
import com.ljyh.mei.ui.screen.setting.component.SwitchPreference

/** 按来源配置「记忆播放位置」。默认仅播客电台开启，其余来源默认关闭。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackMemorySettingsScreen() {
    val navController = LocalNavController.current
    val viewModel: PlaybackMemorySettingsViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val overrides by viewModel.overrides.collectAsStateWithLifecycle()

    MeiPinnedLazyPage(
        title = "记忆播放位置",
        bottomPadding = LocalPlayerAwareWindowInsets.current.asPaddingValues().calculateBottomPadding(),
        horizontalContentPadding = 0.dp,
        largeTitleHorizontalPadding = meiPageGutter(),
        onNavigateBack = navController::navigateUp,
    ) {
        item(key = "page-content") {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                PreferenceSection("播客电台") {
                    if (state.radios.isEmpty()) {
                        PreferenceEntry(
                            title = { Text(if (state.loading) "正在加载电台…" else "暂无已关注电台") },
                            description = state.error,
                            onClick = if (!state.loading) ({ viewModel.load() }) else null,
                        )
                    } else {
                        state.radios.forEach { (id, name) ->
                            val key = "podcast:$id"
                            SwitchPreference(
                                title = { Text(name) },
                                description = "默认开启；关闭后从头播放且不再记录进度",
                                checked = overrides[key] ?: true,
                                onCheckedChange = { viewModel.setEnabled(key, it) },
                            )
                        }
                    }
                }
                PreferenceSection("我的歌单") {
                    if (state.playlists.isEmpty()) {
                        PreferenceEntry(
                            title = { Text(if (state.loading) "正在加载歌单…" else "暂无歌单") },
                            onClick = if (!state.loading) ({ viewModel.load() }) else null,
                        )
                    } else {
                        state.playlists.forEach { (id, name) ->
                            val key = "playlist:$id"
                            SwitchPreference(
                                title = { Text(name) },
                                description = "默认关闭；开启后从上次位置继续",
                                checked = overrides[key] ?: false,
                                onCheckedChange = { viewModel.setEnabled(key, it) },
                            )
                        }
                    }
                }
                PreferenceSection("其他来源") {
                    otherSources.forEach { (key, label) ->
                        SwitchPreference(
                            title = { Text(label) },
                            description = "默认关闭",
                            checked = overrides[key] ?: false,
                            onCheckedChange = { viewModel.setEnabled(key, it) },
                        )
                    }
                }
            }
        }
    }
}

private val otherSources: List<Pair<String, String>> = listOf(
    "album" to "专辑",
    "daily" to "每日推荐",
    "search" to "搜索",
    "history" to "最近播放",
    "local" to "本地音乐",
    "artist" to "歌手",
    "recommendation" to "推荐",
    "recognition" to "听歌识曲",
    "radio" to "私人 FM",
    "manual" to "手动添加",
    "other" to "其他播放列表",
)
