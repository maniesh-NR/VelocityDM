package com.velocitydm.shared.engine

/**
 * The JNI skin over the embedded Rust engine (S8-W2, gate 0020): six
 * exported symbols in `libvdm_jni.so` (crates/vdm-jni).
 *
 * ABI: BYTE ARRAYS both ways — JSON crosses the boundary as UTF-8
 * bytes because JNI strings are modified UTF-8 and request bodies
 * carry arbitrary filenames (the gate's ATKR HIGH-3 condition). Every
 * Rust skin is catch_unwind-guarded; `init` throws
 * [IllegalStateException] with the reason on a bad config instead of
 * returning a half-initialized engine.
 *
 * Load failure ([UnsatisfiedLinkError] — a build without the native
 * library) is caught by [NativeEngine] and surfaced as an honest
 * error state: there is no fallback engine (SegmentEngine is retired).
 */
object VdmNative {

    @Volatile
    private var loaded = false

    /** Load the library once; an explicit path (jvmTest witness)
     *  bypasses System.loadLibrary's search. */
    @Synchronized
    fun load(libPath: String? = null) {
        if (loaded) return
        if (libPath != null) {
            System.load(libPath)
        } else {
            System.loadLibrary("vdm_jni")
        }
        loaded = true
    }

    /** True when the library is (or became) loadable — the honest
     *  probe for the local-mode banner. */
    fun available(): Boolean = try {
        load()
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** `init(configJson)`: {"downloadDir": "..."} — the dir is
     *  validated in Rust (create + write probe); throws
     *  [IllegalStateException] with the reason on failure. Returns the
     *  engine handle (never 0 on success). */
    external fun init(configJson: ByteArray): Long

    /** `call(handle, requestJson)`: the JSON-RPC 2.0 ferry — the full
     *  daemon method surface (with `queue.set onQueueDrained` blocked
     *  in-process). Returns the serialized response envelope. */
    external fun call(handle: Long, requestJson: ByteArray): ByteArray

    /** `pollEvents(handle)`: buffered engine events as a JSON array
     *  (the same shapes the SSE stream emits; `[]` when quiet). */
    external fun pollEvents(handle: Long): ByteArray

    /** `isStopped(handle)`: the shutdown oracle — set by
     *  `daemon.shutdown` and by destroy; the poll loop's exit signal. */
    external fun isStopped(handle: Long): Boolean

    /** `destroy(handle)`: exactly-once teardown (stop drainer, shut
     *  the engine down, join). Never throws. */
    external fun destroy(handle: Long)

    /** `version()`: the engine's semantic version (daemon.info parity). */
    external fun version(): ByteArray
}
