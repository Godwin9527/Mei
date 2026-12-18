package com.ljyh.mei.ui.screen.setting

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ljyh.mei.constants.UserIdKey
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.data.repository.PodcastRepository
import com.ljyh.mei.data.repository.UserRepository
import com.ljyh.mei.di.repository.PlaybackProgressRepository
import com.ljyh.mei.playback.PlaybackMemoryPolicy
import com.ljyh.mei.utils.preferences.dataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** 设置 → 播放体验 → 记忆播放位置：按电台 / 歌单 / 其他来源逐项开关。 */
@HiltViewModel
class PlaybackMemorySettingsViewModel @Inject constructor(
    private val podcastRepository: PodcastRepository,
    private val userRepository: UserRepository,
    private val playbackMemoryPolicy: PlaybackMemoryPolicy,
    private val progressRepository: PlaybackProgressRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val radios: List<Pair<Long, String>> = emptyList(),
        val playlists: List<Pair<Long, String>> = emptyList(),
        val error: String? = null,
    )

    val overrides: StateFlow<Map<String, Boolean>> = playbackMemoryPolicy.overrides

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            val radiosResult = podcastRepository.subscribedRadios()
            val radios = when (radiosResult) {
                is Resource.Success -> radiosResult.data
                    .filter { it.id > 0 }
                    .map { it.id to it.name.ifBlank { "播客 ${it.id}" } }
                else -> emptyList()
            }
            val uid = context.dataStore.data.first()[UserIdKey].orEmpty()
            val playlists = if (uid.isNotBlank()) {
                when (val playlistResult = userRepository.getUserPlaylist(uid, 100)) {
                    is Resource.Success -> playlistResult.data.playlists
                        .map { it.id to it.name.ifBlank { "歌单 ${it.id}" } }
                    else -> emptyList()
                }
            } else emptyList()
            _state.value = UiState(
                loading = false,
                radios = radios,
                playlists = playlists,
                error = (radiosResult as? Resource.Error)?.message,
            )
        }
    }

    fun setEnabled(key: String, enabled: Boolean) {
        if (key.isBlank()) return
        viewModelScope.launch {
            playbackMemoryPolicy.setEnabled(key, enabled)
            // 关闭后立即清掉最后来自该集合的进度，之后不再写入也不续播。
            if (!enabled) progressRepository.clearBySource(key)
        }
    }
}
