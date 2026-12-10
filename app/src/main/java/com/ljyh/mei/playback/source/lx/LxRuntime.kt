package com.ljyh.mei.playback.source.lx

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.evaluate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 脚本宿主。一个实例可以被多次解析复用。
 *
 * 过去每次 use() 都新建 QuickJS 并把上百 KB 的脚本重新初始化一遍，而脚本在
 * `inited` 之后还会挂面板校验、IP 探测和长周期轮询。这些定时器原先走
 * `__meiDelay`（async binding），quickjs-kt 的 evaluate() 会等所有活跃的
 * native async job 结束才返回，长轮询让初始化永远不返回，于是导入和播放都
 * 卡在 15 秒超时。现在：
 *
 * 1. 定时器交给宿主调度，回调通过 `__meiHost.fireTimer` 投递，不再占用 async job；
 * 2. 初始化成功的实例按脚本 id 缓存，后续请求直接复用，不用每次重跑初始化；
 * 3. 只有初始化超时或实例疑似僵死时才丢弃重建。
 */
class LxRuntime(
    private val preload: String,
    private val httpFactory: () -> LxHttpTransport = { LxHttpTransport() },
    private val initialTimeoutMillis: Long = 20_000,
    private val maxCachedScripts: Int = 2,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private val live = LinkedHashMap<String, Live>()

    init {
        // 脚本常驻后，它自己挂的轮询（心跳、面板校验）也会一直跑。
        // 空闲一段时间就关掉，别让实例在后台无意义地发请求。
        scope.launch {
            while (true) {
                delay(IDLE_SWEEP_MILLIS)
                gate.withLock {
                    val cutoff = System.currentTimeMillis() - IDLE_CLOSE_AFTER_MILLIS
                    live.filterValues { !it.busy && it.lastUsedAt < cutoff }
                        .forEach { (key, instance) ->
                            live.remove(key)
                            instance.close()
                        }
                }
            }
        }
    }

    suspend fun <T> use(script: LxScript, code: String, block: suspend Session.() -> T): T =
        withContext(Dispatchers.Default) {
            val instance = gate.withLock { obtain(script, code) }
            instance.begin()
            try {
                instance.session.block()
            } catch (timeout: TimeoutCancellationException) {
                // 超时后脚本可能停在半途，别把僵死实例留给下一次调用。
                gate.withLock {
                    if (live[instance.key] === instance) live.remove(instance.key)
                }
                instance.close()
                throw timeout
            } finally {
                instance.end()
            }
        }

    private suspend fun obtain(script: LxScript, code: String): Live {
        val key = script.id
        val hash = code.hashCode()
        live[key]?.let { cached ->
            if (cached.codeHash == hash) return cached
            live.remove(key)
            cached.close()
        }
        val created = withTimeout(initialTimeoutMillis) { create(script, code, hash) }
        live[key] = created
        trim()
        return created
    }

    /** 只保留最近使用的几个脚本，其余关掉，避免每个脚本都常驻 32MB 的 QuickJS 堆。 */
    private fun trim() {
        if (live.size <= maxCachedScripts) return
        // 正在被解析使用的实例不能关，宁可短暂超出上限。
        val closable = live.entries
            .filter { !it.value.busy }
            .sortedBy { it.value.lastUsedAt }
            .take(live.size - maxCachedScripts)
        closable.forEach {
            live.remove(it.key)
            it.value.close()
        }
    }

    private suspend fun create(script: LxScript, code: String, hash: Int): Live {
        val http = httpFactory()
        val js = QuickJs.create(Dispatchers.IO)
        val timers = ConcurrentHashMap<String, Job>()
        fun cancelTimer(id: String) { timers.remove(id)?.cancel() }

        // 脚本在 inited 之后会顺手探测 IP、上报面板状态。这些请求与初始化结果无关，
        // 却都会被 evaluate() 当作未完成的 native job 等掉，所以初始化阶段先压低超时。
        http.requestTimeoutCapMillis = INITIALIZE_REQUEST_TIMEOUT_MILLIS

        js.memoryLimit = 32L * 1024 * 1024
        js.maxStackSize = 512L * 1024
        js.evaluationTimeoutMillis = 2_000
        js.asyncFunction("__meiHttp") { args -> http.request(args[0] as String) }
        js.function("__meiCancel") { args -> http.cancel(args[0] as String); null }
        js.function("__meiCrypto") { args -> LxCrypto.invoke(args[0] as String) }
        js.function("__meiSchedule") { args ->
            val id = args[0] as String
            val millis = (args[1] as Number).toLong().coerceIn(0L, MAX_TIMER_MILLIS)
            cancelTimer(id)
            timers[id] = scope.launch {
                delay(millis)
                timers.remove(id)
                // 回调里通常还会再发请求：这次 evaluate 会顺带跑完它发起的 native 调用。
                runCatching { js.evaluate<Any?>("__meiHost.fireTimer(${JsonPrimitive(id)})") }
            }
            null
        }
        js.function("__meiClearTimer") { args -> cancelTimer(args[0] as String); null }

        try {
            js.evaluate<Any?>(preload, filename = "lx-host.js")
            val info = buildJsonObject {
                put("name", script.name); put("version", script.version); put("author", script.author)
                put("description", script.description); put("homepage", script.homepage); put("rawScript", code)
            }
            js.evaluate<Any?>("__meiHost.setup($info)")
            js.evaluate<Any?>(code, filename = "user-source.js")
            val raw = js.evaluate<String>("__meiHost.capabilities()")
            val sources = lxJson.decodeFromString<Map<String, LxCapability>>(raw)
                .filter { (id, c) ->
                    id in setOf("wy", "tx", "kw", "kg", "mg", "local") &&
                        c.type == "music" && "musicUrl" in c.actions
                }
            require(sources.isNotEmpty()) { "Script has no musicUrl capability" }
            // 初始化完成，恢复正常请求超时。
            http.requestTimeoutCapMillis = LxHttpTransport.MAX_REQUEST_TIMEOUT_MILLIS
            return Live(script.id, hash, js, http, timers, Session(js, sources))
        } catch (e: Throwable) {
            timers.values.forEach { it.cancel() }
            timers.clear()
            runCatching { http.close() }
            runCatching { js.close() }
            throw e
        }
    }

    private class Live(
        val key: String,
        val codeHash: Int,
        private val js: QuickJs,
        private val http: LxHttpTransport,
        private val timers: ConcurrentHashMap<String, Job>,
        val session: Session,
    ) {
        @Volatile var lastUsedAt: Long = System.currentTimeMillis()
        private val users = AtomicInteger(0)

        val busy: Boolean get() = users.get() > 0

        fun begin() {
            users.incrementAndGet()
            lastUsedAt = System.currentTimeMillis()
        }

        fun end() {
            users.decrementAndGet()
            lastUsedAt = System.currentTimeMillis()
        }

        fun close() {
            timers.values.forEach { it.cancel() }
            timers.clear()
            runCatching { http.close() }
            runCatching { js.close() }
        }
    }

    class Session internal constructor(
        private val js: QuickJs,
        val sources: Map<String, LxCapability>,
    ) {
        suspend fun musicUrl(candidate: LxCandidate, quality: String): String {
            val key = "result_" + UUID.randomUUID().toString().replace("-", "")
            val request = buildJsonObject {
                put("source", candidate.source); put("action", "musicUrl")
                put("info", buildJsonObject {
                    put("type", if (candidate.source == "local") JsonNull else JsonPrimitive(quality))
                    put("musicInfo", candidate.musicInfo)
                })
            }
            // evaluate() drains native async jobs. The host retains the resolved JS value by key.
            js.evaluate<Any?>("__meiHost.request(${JsonPrimitive(key)}, $request)")
            return js.evaluate<String>("__meiHost.result(${JsonPrimitive(key)})")
        }
    }

    private companion object {
        /** 脚本的定时器最长 24 小时，超过就不排，避免协程无限常驻。 */
        const val MAX_TIMER_MILLIS = 24L * 60 * 60 * 1000

        /** 初始化阶段单次请求的上限；面板探测、IP 探测不应拖住启动。 */
        const val INITIALIZE_REQUEST_TIMEOUT_MILLIS = 3_500L

        /** 空闲多久后关闭常驻实例，顺带停掉脚本自己的轮询。 */
        const val IDLE_CLOSE_AFTER_MILLIS = 10L * 60 * 1000
        const val IDLE_SWEEP_MILLIS = 60_000L
    }
}
