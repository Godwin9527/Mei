package com.ljyh.mei.playback

import android.content.Context
import androidx.datastore.preferences.core.edit
import com.ljyh.mei.constants.PlaybackMemoryOverridesKey
import com.ljyh.mei.playback.queue.QueueSource
import com.ljyh.mei.playback.source.PodcastTrackRegistry
import com.ljyh.mei.utils.preferences.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 「记忆播放位置」的持久化策略：决定某个歌单 / 电台 / 来源是否记录单曲进度并在再次播放时续播。
 *
 * 默认只有播客电台开启，其余来源（歌单、专辑、每日推荐、搜索、最近播放、本地等）默认关闭，
 * 用户改过的项才写进 [PlaybackMemoryOverridesKey]。写入、续播、快照恢复、播客显式续播
 * 都从这里取同一个答案，避免各处写法不一致（2.3.11 及之前只有两个入口做了临时抑制，
 * 重启后还会丢）。
 */
@Singleton
class PlaybackMemoryPolicy @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _overrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val overrides: StateFlow<Map<String, Boolean>> = _overrides.asStateFlow()

    @Volatile
    private var loaded = false

    init {
        scope.launch {
            context.dataStore.data
                .map { parse(it[PlaybackMemoryOverridesKey]) }
                .distinctUntilChanged()
                .collect {
                    _overrides.value = it
                    loaded = true
                }
        }
    }

    /** 冷启动时等 DataStore 读出来再判断，避免第一首歌按默认值误判。 */
    suspend fun awaitLoaded() {
        if (loaded) return
        withTimeoutOrNull(1_500L) {
            context.dataStore.data.first()
        }?.let { prefs ->
            _overrides.value = parse(prefs[PlaybackMemoryOverridesKey])
            loaded = true
        }
    }

    fun isKeyEnabled(key: String): Boolean =
        _overrides.value[key] ?: defaultEnabled(key)

    fun isEnabled(source: QueueSource?): Boolean {
        val key = memoryKeyOf(source) ?: return false
        return isKeyEnabled(key)
    }

    /**
     * 播放服务用：source 可能因旧快照缺失，此时用 [PodcastTrackRegistry] 兜底认播客，
     * 非播客来源一律视为未开启。
     */
    fun isMemoryEnabled(source: QueueSource?, mediaId: String? = null): Boolean {
        val key = memoryKeyOf(source)
            ?: if (!mediaId.isNullOrBlank() && PodcastTrackRegistry.contains(mediaId)) KEY_PODCAST_FALLBACK
            else return false
        return isKeyEnabled(key)
    }

    suspend fun setEnabled(key: String, enabled: Boolean) {
        if (key.isBlank()) return
        context.dataStore.edit { prefs ->
            val current = parse(prefs[PlaybackMemoryOverridesKey]).toMutableMap()
            if (enabled == defaultEnabled(key)) current.remove(key) else current[key] = enabled
            prefs[PlaybackMemoryOverridesKey] = json.encodeToString(current.toMap())
        }
        _overrides.value = _overrides.value.toMutableMap().apply {
            if (enabled == defaultEnabled(key)) remove(key) else put(key, enabled)
        }
        loaded = true
    }

    private fun defaultEnabled(key: String): Boolean = key.startsWith(PREFIX_PODCAST)

    private fun parse(raw: String?): Map<String, Boolean> = runCatching {
        if (raw.isNullOrBlank()) emptyMap() else json.decodeFromString<Map<String, Boolean>>(raw)
    }.getOrDefault(emptyMap())

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        const val PREFIX_PODCAST = "podcast:"
        const val KEY_PODCAST_FALLBACK = "podcast:_"
    }
}

/**
 * 队列来源 → 记忆开关的键。
 *
 * 歌单与播客电台按具体 id 各占一个开关；专辑、搜索、每日推荐等来源的 id 不稳定，
 * 按来源类型共用一个开关。没有来源（null）不记忆。
 */
fun memoryKeyOf(source: QueueSource?): String? {
    val type = source?.type ?: return null
    val id = source.id?.takeIf { it.isNotBlank() }
    return when (type) {
        QueueSource.Type.PLAYLIST -> id?.let { "playlist:$it" }
        QueueSource.Type.PODCAST -> "podcast:${id ?: "_"}"
        QueueSource.Type.ALBUM -> "album"
        QueueSource.Type.DAILY -> "daily"
        QueueSource.Type.LOCAL -> "local"
        QueueSource.Type.SEARCH -> "search"
        QueueSource.Type.ARTIST -> "artist"
        QueueSource.Type.HISTORY -> "history"
        QueueSource.Type.RECOMMENDATION -> "recommendation"
        QueueSource.Type.RECOGNITION -> "recognition"
        QueueSource.Type.RADIO -> "radio"
        QueueSource.Type.MANUAL -> "manual"
        QueueSource.Type.OTHER -> "other"
    }
}
