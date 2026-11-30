package com.velocitydm.shared.engine

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * LIVE integration witness (S8-W2, gate 0020): the REAL Rust engine —
 * the host-built `libvdm_jni.so` cdylib — driven through the JNI byte
 * array ABI and the [NativeEngine] contract, against an in-process
 * HTTP server (the drip server makes pause/resume observable mid-
 * download; the fast server witnesses completion, the on-disk file,
 * and the emoji+CJK filename golden — sanitize_filename only replaces
 * path-unsafe ASCII, so astral + CJK names survive byte-exact).
 *
 * Runs ONLY when the environment points at the host library:
 *
 *   VDM_NATIVE_LIB=/abs/path/to/libvdm_jni.so
 *
 * CI never sets this in the byte-identical android-frontend job (it
 * has no Rust toolchain) — the test skips there; the preview job
 * `android-native-engine` builds the cdylib and runs it for real.
 * On-device runtime (ART, arm64 load path, mobile networks) remains
 * owner verification (D5:A) — this witness claims none of it.
 */
class NativeEngineLiveTest {

    private val libPath: String? = System.getenv("VDM_NATIVE_LIB")

    private fun skip(): Boolean = libPath == null

    private fun await(timeoutMs: Long = 15_000, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching(cond).getOrDefault(false)) return
            Thread.sleep(50)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms: $what")
    }

    /** A JDK HttpServer: `fast` serves the whole body at once; the drip
     *  variant throttles so pause/resume are observable mid-flight. */
    private fun startServer(drip: Boolean, body: ByteArray): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex: HttpExchange ->
            try {
                if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                    // the engine probes with HEAD first (task.rs): advertise
                    // no body — the ranged-GET fallback fills the size
                    ex.sendResponseHeaders(200, -1)
                } else if (drip) {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    val out = ex.responseBody
                    var i = 0
                    while (i < body.size) {
                        val n = minOf(8 * 1024, body.size - i)
                        out.write(body, i, n)
                        out.flush()
                        i += n
                        Thread.sleep(40)
                    }
                    out.close()
                } else {
                    ex.responseHeaders.add("Content-Type", "application/octet-stream")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            } catch (_: InterruptedException) {
                // test teardown can cut a drip mid-write
            } catch (_: Exception) {
                // client-side aborts during teardown are expected
            } finally {
                runCatching { ex.close() }
            }
        }
        server.start()
        return server
    }

    private fun tmpdir(tag: String): File {
        val d = File(System.getProperty("java.io.tmpdir"), "vdm-native-test-$tag-${System.nanoTime()}")
        d.mkdirs()
        return d
    }

    // --------------------------------------------------------- raw JNI layer

    @Test
    fun rawFerryVersionInfoEventsAndDestroy() {
        if (skip()) return
        VdmNative.load(libPath)
        val dir = tmpdir("raw")
        val handle = VdmNative.init(
            """{"downloadDir":"${dir.absolutePath.replace("\\", "\\\\")}"}""".toByteArray(),
        )
        assertTrue(handle != 0L, "init returned a null handle")

        // version() == daemon.info.version (the shared semantic version)
        val version = VdmNative.version().toString(Charsets.UTF_8)
        val info = Json.parseToJsonElement(
            VdmNative.call(handle, """{"jsonrpc":"2.0","id":1,"method":"daemon.info"}""".toByteArray())
                .toString(Charsets.UTF_8),
        ).jsonObject["result"]!!.jsonObject
        assertEquals(version, info["version"]!!.jsonPrimitive.content)

        // quiet engine drains to []
        assertEquals("[]", VdmNative.pollEvents(handle).toString(Charsets.UTF_8))

        // the in-process onQueueDrained hard block (gate 0020 ATKR HIGH-5)
        val blocked = VdmNative.call(
            handle,
            """{"jsonrpc":"2.0","id":2,"method":"queue.set","params":{"onQueueDrained":"reboot"}}""".toByteArray(),
        ).toString(Charsets.UTF_8)
        assertTrue(blocked.contains("onQueueDrained"), "expected the hard block, got: $blocked")

        // e2e through the raw ferry: event ordering + the file on disk
        val body = "velocitydm-native-e2e".toByteArray()
        val server = startServer(drip = false, body = body)
        val url = "http://127.0.0.1:${server.address.port}/f.bin"
        val add = VdmNative.call(
            handle,
            """{"jsonrpc":"2.0","id":3,"method":"downloads.add","params":{"url":"$url"}}""".toByteArray(),
        ).toString(Charsets.UTF_8)
        assertTrue(add.contains("\"id\""), "add reply: $add")

        // ACCUMULATE across polls — pollEvents drains the bounded queue, so a
        // CI scheduler split can deliver task-added and task-completed in two
        // separate drains; overwriting would lose the first event and the
        // ordering check could never turn true (caught: 4 red runs on the
        // v1.1.0 tag-cut CI, all passed locally).
        var events = ""
        await(what = "task-added then task-completed events") {
            events += VdmNative.pollEvents(handle).toString(Charsets.UTF_8)
            val added = events.indexOf("\"task-added\"")
            val completed = events.indexOf("\"task-completed\"")
            added in 0 until completed
        }
        assertTrue(events.contains("\"task-completed\""), "events: $events")
        await(what = "the completed row in downloads.list") {
            VdmNative.call(handle, """{"jsonrpc":"2.0","id":4,"method":"downloads.list"}""".toByteArray())
                .toString(Charsets.UTF_8).contains("\"completed\"")
        }
        assertTrue(File(dir, "f.bin").exists(), "file missing in ${dir.absolutePath}")

        // shutdown oracle + exactly-once destroy
        VdmNative.call(handle, """{"jsonrpc":"2.0","id":5,"method":"daemon.shutdown"}""".toByteArray())
        await(what = "isStopped after daemon.shutdown") { VdmNative.isStopped(handle) }
        VdmNative.destroy(handle)
        server.stop(0)
    }

    // ------------------------------------------------------ NativeEngine API

    @Test
    fun nativeEngineLifecyclePauseResumeRemove() {
        if (skip()) return
        VdmNative.load(libPath)
        val dir = tmpdir("lifecycle")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = NativeEngine(scope, dir.absolutePath)
        try {
            assertNull(engine.loadError, "loadError: ${engine.loadError}")

            // a slow drip keeps the download in flight long enough to
            // observe paused (sticky, userPaused) / downloading / removed
            val server = startServer(drip = true, body = ByteArray(512 * 1024))
            val url = "http://127.0.0.1:${server.address.port}/big.bin"
            try {
                val id = runBlocking { engine.add(url, dir.absolutePath, DownloadOptions()) }
                assertTrue(id > 0, "add returned $id")
                await(what = "downloading state") {
                    engine.tasks.any { it.id == id && it.state == "downloading" }
                }
                engine.pause(id)
                await(what = "paused with userPaused=true (sticky per-id pause)") {
                    engine.tasks.any { it.id == id && it.state == "paused" && it.userPaused == true }
                }
                runBlocking { engine.resume(id) }
                await(what = "downloading again after resume") {
                    engine.tasks.any { it.id == id && (it.state == "downloading" || it.state == "completed") }
                }
                runBlocking { engine.remove(id) }
                await(what = "task removed from the list") {
                    engine.tasks.none { it.id == id }
                }
            } finally {
                server.stop(0)
            }
        } finally {
            // exactly-once teardown; the second call is a Kotlin-side no-op
            engine.destroy()
            engine.destroy()
            scope.cancel()
        }
    }

    @Test
    fun nativeEngineCompletionAndEmojiCjkFilename() {
        if (skip()) return
        VdmNative.load(libPath)
        val dir = tmpdir("emoji")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = NativeEngine(scope, dir.absolutePath)
        try {
            assertNull(engine.loadError, "loadError: ${engine.loadError}")
            val body = "emoji-cjk-payload".toByteArray()
            val server = startServer(drip = false, body = body)
            try {
                val url = "http://127.0.0.1:${server.address.port}/x"
                val name = "🎉中文 file.bin"
                val id = runBlocking {
                    engine.add(url, dir.absolutePath, DownloadOptions(filename = name))
                }
                assertTrue(id > 0, "add returned $id")
                await(what = "completed row") {
                    engine.tasks.any { it.id == id && it.state == "completed" && it.done == body.size.toLong() }
                }
                // sanitize_filename replaces only path-unsafe ASCII — the
                // astral + CJK name survives byte-exact (the jbyteArray ABI
                // is UTF-8 end to end; a jstring ABI would corrupt it)
                assertTrue(File(dir, name).exists(), "expected $name in ${dir.absolutePath}")
            } finally {
                server.stop(0)
            }
        } finally {
            engine.destroy()
            scope.cancel()
        }
    }
}
