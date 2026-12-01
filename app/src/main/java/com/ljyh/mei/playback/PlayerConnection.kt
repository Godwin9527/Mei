package com.ljyh.mei.playback

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
import androidx.media3.common.Player.REPEAT_MODE_ALL
import androidx.media3.common.Player.REPEAT_MODE_OFF
import androidx.media3.common.Player.REPEAT_MODE_ONE
import androidx.media3.common.Player.STATE_ENDED
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import com.ljyh.mei.data.model.domain.createPlaceholder
import com.ljyh.mei.data.model.domain.metadata
import com.ljyh.mei.data.model.domain.toMediaItem
import com.ljyh.mei.data.model.domain.toMediaMetadata
import com.ljyh.mei.data.network.Resource
import com.ljyh.mei.di.AppDatabase
import com.ljyh.mei.extensions.currentMetadata
import com.ljyh.mei.extensions.getCurrentQueueIndex
import com.ljyh.mei.extensions.getQueueWindows
import com.ljyh.mei.playback.queue.ListQueue
import com.ljyh.mei.playback.queue.Queue
import com.ljyh.mei.playback.queue.QueueSource
import com.ljyh.mei.playback.queue.queueSource
import com.ljyh.mei.utils.log.reportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber


@UnstableApi
class PlayerConnection(
    context: Context,
    binder: MusicService.MusicBinder,
    val database: AppDatabase,
    scope: CoroutineScope,
) : Player.Listener {

    init {
        Timber.tag("PlayerConnection").d("PlayerConnection initialized")
    }

    val service = binder.service
    val player = service.player

    val playbackState = MutableStateFlow(player.playbackState)
    private val playWhenReady = MutableStateFlow(player.playWhenReady)

    val isPlaying = combine(playbackState, playWhenReady) { playbackState, playWhenReady ->
        playWhenReady && playbackState != STATE_ENDED
    }.stateIn(
        scope,
        SharingStarted.Lazily,
        player.playWhenReady && player.playbackState != STATE_ENDED
    )

    val mediaMetadata = MutableStateFlow(player.currentMetadata)
    val queueTitle = MutableStateFlow<String?>(null)

    /**
     * 当前队列的来源（歌单 / 专辑 / 电台…）。音乐库首页据此判断哪张卡片「正在播放」，
     * 以及切换播放模式时该记到哪个集合名下。
     */
    val currentQueueSource = MutableStateFlow<QueueSource?>(null)
    val queueWindows = MutableStateFlow<List<Timeline.Window>>(emptyList())
    val currentMediaItemIndex = MutableStateFlow(-1)
    val currentWindowIndex = MutableStateFlow(-1)
    val isFMMode = MutableStateFlow(service.isFmMode())

    // 这里 repeatMode 我们存储对应的 PlayMode 枚举值(int)，用于 UI 显示
    val repeatMode = MutableStateFlow(PlayMode.REPEAT_MODE_ALL.mode)
    // 同时也暴露原始的 shuffle 状态
    val shuffleModeEnabled = MutableStateFlow(false)

    val canSkipPrevious = MutableStateFlow(true)
    val canSkipNext = MutableStateFlow(true)

    val error = MutableStateFlow<PlaybackException?>(null)

    init {
        player.addListener(this)
        updateAllStates()
    }

    private fun updateAllStates() {
        playbackState.value = player.playbackState
        playWhenReady.value = player.playWhenReady
        mediaMetadata.value = player.currentMetadata
        queueTitle.value = service.queueTitle
        queueWindows.value = player.getQueueWindows()
        currentWindowIndex.value = player.getCurrentQueueIndex()
        currentMediaItemIndex.value = player.currentMediaItemIndex
        currentQueueSource.value = player.currentMediaItem?.queueSource
        isFMMode.value = service.isFmMode()

        updatePlayModeState() // 核心：更新播放模式
        updateCanSkipPreviousAndNext()
    }

    fun isPlaying(id: String): Boolean {
        return mediaMetadata.value?.id.toString() == id && isPlaying.value
    }
    fun onTrackClicked(
        trackId: String,
        buildQueue: () -> ListQueue?,
        fallbackSource: QueueSource? = null,
        startPositionMs: Long = 0L,
    ) {
        // Rebuild the list selected by the user. The existing queue may contain the same song
        // from another source or have a different shuffle order.
        val startPosition = startPositionMs.coerceAtLeast(0L).toInt()
        val selectedQueue = buildQueue()?.startingAt(trackId, startPosition)
        if (selectedQueue != null) {
            playQueue(selectedQueue, startInShuffleMode = false)
            return
        }
        // A partial or loading list can still play the exact tapped song. It must not fall back
        // to a different queue whose order and source do not match this tap.
        playQueue(
            ListQueue(
                id = "track_$trackId",
                items = listOf(trackId to createPlaceholder(trackId)),
                position = startPosition,
                source = fallbackSource ?: QueueSource(QueueSource.Type.OTHER, title = "单曲播放"),
            ),
            startInShuffleMode = false,
        )
    }

    fun fmStart(firstSongId: String? = null) {

        service.scope.launch {
            service.queueManager.startFmModeById(firstSongId)
        }
    }


    fun playQueue(queue: ListQueue, startInShuffleMode: Boolean = player.shuffleModeEnabled) {
        service.queueManager.playQueue(queue, startInShuffleMode = startInShuffleMode)
    }
    fun playNext(item: MediaItem, source: QueueSource? = null) = playNext(listOf(item), source)

    fun playNext(items: List<MediaItem>, source: QueueSource? = null) {
        service.playNext(items, source)
    }

    fun addToQueue(item: MediaItem, source: QueueSource? = null) = addToQueue(listOf(item), source)

    fun addToQueue(items: List<MediaItem>, source: QueueSource? = null) {
        service.addToQueue(items, source)
    }

    fun seekToNext() {
        // 原生 Shuffle 模式下，seekToNext 会自动跳到随机的下一首，不需要额外逻辑
        if (player.hasNextMediaItem()) {
            player.seekToNext()
            // 通常不需要重新 prepare，除非出错
            if (!player.playWhenReady) player.playWhenReady = true
        }
    }

    fun seekToPrevious() {
        if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        } else {
            player.seekTo(0)
        }

        if (!player.playWhenReady) player.playWhenReady = true
    }

    /**
     * 切换播放模式，四态轮转：
     * 列表循环 → 随机 → 单曲循环 → 顺序播放 → 列表循环。
     *
     * 之前这里用 `LoopPlaybackKey` 决定「列表」是 ALL 还是 OFF，但那个开关只在设置页
     * 有默认值 true：DataStore 里没写过时读出来是 null，`null == true` 恒为 false。
     * 于是「列表循环」永远落到 REPEAT_MODE_OFF，而 UI 又把 OFF 画成循环图标，
     * 表现成「图标是循环、实际播完最后一首就停」。「播完停止」现在由独立的
     * 顺序播放态承担，按钮上能看见，也就不再需要那个开关。
     */
    fun switchPlayMode() {
        // 基于当前的 UI 状态决定下一步
        // 注意：这里不需要返回 Int，因为操作完 Player 后，ExoPlayer 会回调 Listener，
        // Listener 会调用 updatePlayModeState() 更新 repeatMode Flow，
        // UI 观察 Flow 自动变化。这样才可靠。
        when (PlayMode.fromInt(repeatMode.value) ?: PlayMode.REPEAT_MODE_ALL) {
            PlayMode.REPEAT_MODE_ALL -> {
                // 列表循环 → 随机：随机模式下同样整轮循环
                service.setShuffleModeEnabled(true)
                player.repeatMode = REPEAT_MODE_ALL
            }
            PlayMode.SHUFFLE_MODE_ALL -> {
                // 随机 → 单曲循环
                service.setShuffleModeEnabled(false)
                player.repeatMode = REPEAT_MODE_ONE
            }
            PlayMode.REPEAT_MODE_ONE -> {
                // 单曲循环 → 顺序播放：播完最后一首停止
                service.setShuffleModeEnabled(false)
                player.repeatMode = REPEAT_MODE_OFF
            }
            PlayMode.REPEAT_MODE_OFF -> {
                // 顺序播放 → 列表循环
                service.setShuffleModeEnabled(false)
                player.repeatMode = REPEAT_MODE_ALL
            }
        }
    }


    // --- Listeners ---

    override fun onPlaybackStateChanged(state: Int) {
        playbackState.value = state
        error.value = player.playerError
    }

    override fun onPlayWhenReadyChanged(newPlayWhenReady: Boolean, reason: Int) {
        playWhenReady.value = newPlayWhenReady
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        mediaMetadata.value = mediaItem?.metadata
        currentMediaItemIndex.value = player.currentMediaItemIndex
        currentWindowIndex.value = player.getCurrentQueueIndex()
        currentQueueSource.value = mediaItem?.queueSource
        updateCanSkipPreviousAndNext()
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        isFMMode.value = service.isFmMode()
        queueWindows.value = player.getQueueWindows()
        queueTitle.value = service.queueTitle
        currentMediaItemIndex.value = player.currentMediaItemIndex
        currentWindowIndex.value = player.getCurrentQueueIndex()
        currentQueueSource.value = player.currentMediaItem?.queueSource
        updateCanSkipPreviousAndNext()
    }

    // 监听 Shuffle 变化
    override fun onShuffleModeEnabledChanged(enabled: Boolean) {
        updatePlayModeState() // 统一更新状态
        queueWindows.value = player.getQueueWindows()
        currentWindowIndex.value = player.getCurrentQueueIndex()
        updateCanSkipPreviousAndNext()
    }

    // 监听 Repeat 变化
    override fun onRepeatModeChanged(mode: Int) {
        updatePlayModeState() // 统一更新状态
        updateCanSkipPreviousAndNext()
    }

    override fun onPlayerErrorChanged(playbackError: PlaybackException?) {
        if (playbackError != null) {
            reportException(playbackError)
        }
        error.value = playbackError
    }

    /**
     * 统一计算当前的 PlayMode 并更新 Flow
     * 解决了之前两个 Listener 互相冲突或者覆盖状态的问题
     */
    private fun updatePlayModeState() {
        val isShuffle = player.shuffleModeEnabled
        val pRepeat = player.repeatMode

        shuffleModeEnabled.value = isShuffle

        // UI 状态映射逻辑：
        if (isShuffle) {
            // 只要开了随机，UI 就显示随机图标
            repeatMode.value = PlayMode.SHUFFLE_MODE_ALL.mode
        } else {
            // OFF 必须显示成「顺序播放」：把它画成循环图标，就会出现
            // 「图标是循环、播完最后一首却停住」这种看不出原因的错位。
            repeatMode.value = when (pRepeat) {
                REPEAT_MODE_ONE -> PlayMode.REPEAT_MODE_ONE.mode
                REPEAT_MODE_OFF -> PlayMode.REPEAT_MODE_OFF.mode
                else -> PlayMode.REPEAT_MODE_ALL.mode
            }
        }
    }
    private fun updateCanSkipPreviousAndNext() {
        if (!player.currentTimeline.isEmpty) {
            canSkipPrevious.value = player.isCommandAvailable(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    || player.isCommandAvailable(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
            canSkipNext.value = player.isCommandAvailable(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        } else {
            canSkipPrevious.value = false
            canSkipNext.value = false
        }
    }

    fun dispose() {
        player.removeListener(this)
    }
}

// 保持你的 Enum 不变
enum class PlayMode(val mode: Int) {
    /** 播完最后一首就停，不回到第一首。 */
    REPEAT_MODE_OFF(0),
    REPEAT_MODE_ALL(2),
    REPEAT_MODE_ONE(1),
    SHUFFLE_MODE_ALL(3);

    companion object {
        fun fromInt(value: Int): PlayMode? {
            return entries.find { it.mode == value }
        }
    }
}
