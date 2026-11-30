package com.velocitydm.shared.engine

import com.velocitydm.shared.remote.RemoteMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Pins the LOCAL add payload shapes (S8-W2, gate 0020): the embedded
 * engine honors per-task `options.outDir`, every [DownloadOptions]
 * field crosses, and headers map to array-of-pairs (the Rust
 * `HttpOptions.headers` is `Vec<(String, String)>`). No remote path
 * ever sends these shapes; the remote [RemoteMapper.addParams] shape
 * is regression-pinned alongside so the two cannot drift together.
 */
class NativeMapperTest {

    private fun norm(json: String) = Json.parseToJsonElement(json).jsonObject.toString()

    @Test
    fun localAddParamsFullShape() {
        val opts = DownloadOptions(
            connections = 3,
            mirrors = listOf("https://m1/x", "https://m2/x"),
            headers = linkedMapOf("User-Agent" to "vdm-test", "X-K" to "v"),
            rateLimitBps = 12345L,
            filename = "out.bin",
        )
        assertEquals(
            norm(
                """{"url":"https://example.com/f","options":{"outDir":"/data/dl","filename":"out.bin","rateLimitBps":12345,"connections":3,"mirrors":["https://m1/x","https://m2/x"],"headers":[["User-Agent","vdm-test"],["X-K","v"]]}}""",
            ),
            RemoteMapper.localAddParams("https://example.com/f", "/data/dl", opts).toString(),
        )
    }

    @Test
    fun localAddParamsMinimalDefaults() {
        // defaults: connections 4 crosses (explicit); no mirrors/headers/
        // rateLimitBps; filename absent; outDir always present
        assertEquals(
            """{"url":"https://example.com/f","options":{"outDir":"/data/dl","connections":4}}""",
            RemoteMapper.localAddParams("https://example.com/f", "/data/dl", DownloadOptions()).toString(),
        )
    }

    @Test
    fun magnetParamsRemoteShapeUnchanged() {
        assertEquals(
            """{"magnet":"magnet:?xt=urn:btih:abc"}""",
            RemoteMapper.magnetParams("magnet:?xt=urn:btih:abc").toString(),
        )
    }

    @Test
    fun magnetParamsLocalCarriesOutDir() {
        assertEquals(
            """{"magnet":"magnet:?xt=urn:btih:abc","outDir":"/data/dl"}""",
            RemoteMapper.magnetParams("magnet:?xt=urn:btih:abc", outDir = "/data/dl").toString(),
        )
    }

    @Test
    fun remoteAddParamsShapeUnchanged() {
        // W1 regression pin: the remote payload NEVER carries outDir
        // (the daemon's downloadDir owns placement)
        val opts = DownloadOptions(
            connections = 8,
            mirrors = listOf("https://m/x"),
            filename = "a.bin",
            rateLimitBps = 1L,
        )
        assertEquals(
            """{"url":"https://example.com/f","options":{"filename":"a.bin","rateLimitBps":1}}""",
            RemoteMapper.addParams("https://example.com/f", opts).toString(),
        )
    }
}
