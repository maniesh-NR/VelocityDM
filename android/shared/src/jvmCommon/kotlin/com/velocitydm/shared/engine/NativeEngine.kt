package com.velocitydm.shared.engine

import com.velocitydm.shared.remote.RemoteMapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/**
 * The LOCAL Rust engine (S8-W2, gate 0020): vdm-core embedded in-process
 * through [VdmNative], behind the same [DownloadEngine] contract the
 * retired Kotlin port implemented. The JSON-RPC ferry is the daemon's
 * exact dispatch surface, so snapshot parsing REUSES RemoteMapper (the
 * W1 explicit mapping table — verifying/seeding/notice/userPaused ride
 * along for free).
 *
 * Poll model (spec §2, one code path): `downloads.list` every 200 ms
 * (the gtk3 REFRESH_MS precedent) with an in-place merge keyed by id —
 * rows update in place, new rows append at the end, missing rows drop;
 * events are drained every tick for promptness and ordering but drive
 * no separate state machine. `isStopped` (set by `daemon.shutdown` /
 * destroy) is the only shutdown oracle.
 *
 * Honesty: a library load or init failure sets [loadError] and the
 * engine becomes a surfaced error state — there is no fallback (the
 * Kotlin port is retired; a build without the native library has no
 * working local mode by design, and says so).
 */
class NativeEngine(
    private val scope: CoroutineScope,
    downloadDir: String,
) : DownloadEngine {

    override val tasks = mutableListOf<TaskState>()
    override var listener: ((TaskState) -> Unit)? = null

    /** Load/init failure reason (null = healthy). Surfaced by the UI. */
    var loadError: String? = null
        private set

    private var handle: Long = 0L
    private var nextReqId = 1L
    private var pollJob: Job? = null

    init {
        try {
            File(downloadDir).mkdirs()
            VdmNative.load()
            val cfg = JsonObject(mapOf("downloadDir" to JsonPrimitive(downloadDir)))
            handle = VdmNative.init(cfg.toString().toByteArray(Charsets.UTF_8))
            if (handle == 0L) {
                loadError = "native init returned a null handle"
            } else {
                pollJob = scope.launch { pollLoop() }
            }
        } catch (e: UnsatisfiedLinkError) {
            loadError = "native engine library unavailable: ${e.message}"
        } catch (e: IllegalStateException) {
            // the Rust init's loud config failure (dir validation etc.)
            loadError = "native engine init failed: ${e.message}"
        }
    }

    /** A JSON-RPC call; returns the `result` element or throws. */
    private fun rpc(method: String, params: JsonObject? = null): JsonElement {
        check(handle != 0L) { "engine not initialized: $loadError" }
        val req = JsonObject(
            buildMap {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("id", JsonPrimitive(nextReqId++))
                put("method", JsonPrimitive(method))
                if (params != null) put("params", params)
            },
        )
        val resp = VdmNative.call(handle, req.toString().toByteArray(Charsets.UTF_8))
            .toString(Charsets.UTF_8)
        val obj = runCatching { Json.parseToJsonElement(resp).jsonObject }.getOrNull()
            ?: throw IllegalStateException("unparseable engine reply")
        obj["error"]?.let { err ->
            val msg = runCatching { err.jsonObject["message"]?.jsonPrimitive?.content }.getOrNull()
                ?: "engine error"
            throw IllegalStateException(msg)
        }
        return obj["result"] ?: JsonPrimitive(0)
    }

    // ------------------------------------------------------------ DownloadEngine

    override suspend fun add(url: String, dirPath: String, opts: DownloadOptions): Long {
        if (handle == 0L) return -1L
        return try {
            val params = if (RemoteMapper.isMagnet(url)) {
                RemoteMapper.magnetParams(url, outDir = dirPath)
            } else {
                RemoteMapper.localAddParams(url, dirPath, opts)
            }
            val method = if (RemoteMapper.isMagnet(url)) "downloads.addTorrent" else "downloads.add"
            val id = rpc(method, params).jsonObject["id"]?.let {
                runCatching { it.jsonPrimitive.longOrNull }.getOrNull()
            }
            relist()
            id ?: -1L
        } catch (e: IllegalStateException) {
            -1L
        }
    }

    override fun pause(id: Long) {
        if (handle == 0L) return
        scope.launch { rpc("downloads.pause", JsonObject(mapOf("id" to JsonPrimitive(id)))) }
    }

    override suspend fun resume(id: Long) {
        if (handle == 0L) return
        runCatching { rpc("downloads.resume", JsonObject(mapOf("id" to JsonPrimitive(id)))) }
        relist()
    }

    override suspend fun remove(id: Long) {
        if (handle == 0L) return
        runCatching { rpc("downloads.remove", JsonObject(mapOf("id" to JsonPrimitive(id)))) }
        relist()
    }

    /**
     * Mode-switch semantics (spec §2): per-id STICKY pause — the engine's
     * `downloads.pause` sets userPaused (the scheduler never auto-resumes
     * a user pause), while `downloads.pauseAll` does NOT and would be
     * auto-resumed within a second.
     */
    fun stopAll() {
        if (handle == 0L) return
        val ids = synchronized(tasks) { tasks.filter { it.state != "completed" && it.state != "failed" }.map { it.id } }
        ids.forEach { pause(it) }
    }

    /** Engine shutdown via the ferried surface; the poll loop exits on
     *  isStopped. Local tasks stay resumable (.part/.vdmctl state). */
    fun stop() {
        if (handle == 0L) return
        scope.launch { runCatching { rpc("daemon.shutdown") } }
    }

    /** Exactly-once teardown (ViewModel.onCleared order: cancel poll →
     *  destroy → cancel scope). Safe to call when already stopped. */
    fun destroy() {
        pollJob?.cancel()
        pollJob = null
        val h = handle
        handle = 0L
        if (h != 0L) VdmNative.destroy(h)
    }

    /** The engine's semantic version (daemon.info parity) or null when
     *  the engine did not initialize. */
    fun engineVersion(): String? =
        if (handle == 0L) null
        else runCatching { VdmNative.version().toString(Charsets.UTF_8) }.getOrNull()

    // ---------------------------------------------------------------- polling

    private suspend fun pollLoop() {
        while (scope.isActive && handle != 0L) {
            if (VdmNative.isStopped(handle)) break
            drainEvents()
            relist()
            delay(POLL_MS)
        }
    }

    /** Drain the buffered events (promptness + ordering witness; the
     *  state truth is the relist below — the gate's "one code path"). */
    private fun drainEvents() {
        if (handle == 0L) return
        runCatching {
            VdmNative.pollEvents(handle).toString(Charsets.UTF_8)
        }
    }

    /** `downloads.list` + in-place merge keyed by id (append new, drop
     *  missing, emit changed rows — the RemoteEngine relist semantics
     *  without the SSE/death machinery). */
    private fun relist() {
        if (handle == 0L) return
        val fresh = runCatching {
            val result = rpc("downloads.list")
            RemoteMapper.listFromElement(result)
        }.getOrNull() ?: return
        val changed = mutableListOf<TaskState>()
        synchronized(tasks) {
            val byId = fresh.associateBy { it.id }
            // drop rows the engine no longer lists
            tasks.removeAll { it.id !in byId }
            // update in place
            for (row in tasks.toList()) {
                val n = byId[row.id] ?: continue
                val key = "${row.state}|${row.done}|${row.speed}|${row.error}"
                row.size = n.size
                row.done = n.done
                row.speed = n.speed
                row.state = n.state
                row.error = n.error
                row.notice = n.notice
                row.userPaused = n.userPaused
                val newKey = "${row.state}|${row.done}|${row.speed}|${row.error}"
                if (key != newKey) changed.add(row.copy())
            }
            // append new rows at the end (never reorder)
            val known = tasks.map { it.id }.toHashSet()
            for (n in fresh) {
                if (n.id !in known) {
                    tasks.add(n)
                    changed.add(n)
                }
            }
        }
        changed.forEach { t -> listener?.invoke(t) }
    }

    companion object {
        /** The gtk3 frontend's refresh cadence (spec §2). */
        const val POLL_MS = 200L
    }
}
