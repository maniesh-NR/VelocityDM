//! vdm-jni — the Android in-process binding of the VelocityDM engine (S8-W2,
//! gate 0020, spec `docs/SPECS/S8-ANDROID-ENGINE-WAVE2.md`).
//!
//! Design (all pinned by the spec):
//! - `call` ferries STRAIGHT to [`vdm_rpc::dispatch`] — the app-used method
//!   subset is byte-identical to the daemon surface; the full surface is
//!   ferried with one in-process hard block: `queue.set` params arming
//!   `onQueueDrained` (the scheduler's `sh -c` spawn semantics are
//!   desktop-only; on-device the ferry is the only setter and the download
//!   dir is app-private, so the block is complete).
//! - A dedicated drainer thread owns the engine event [`Receiver`] and
//!   buffers events with a drop-progress-keep-membership policy. The engine
//!   EventBus publishes on a `sync_channel(1024)` while holding the senders
//!   mutex — an undrained receiver would block EVERY publisher (task
//!   threads, the 1 s scheduler tick, any `call` that publishes), so the
//!   JVM side can never be the drain bottleneck.
//! - JNI ABI: `jbyteArray` both ways (JNI strings are modified UTF-8; JSON
//!   bodies carry arbitrary filenames) and every exported fn is wrapped in
//!   `catch_unwind` (a panic unwinding out of `extern "system"` aborts the
//!   process).
//! - The pure-Rust layer below the skins is JVM-free and cargo-tested on
//!   all three required Test jobs.

use jni::objects::{JByteArray, JObject};
use jni::sys::{jboolean, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use vdm_core::engine::events::Event;
use vdm_core::engine::{Engine, EngineConfig};
use vdm_rpc::dispatch;

/// Bounded event buffer shared by the drainer thread and `poll_events`.
struct EventQueue {
    buf: Mutex<VecDeque<Value>>,
    cap: usize,
}

impl EventQueue {
    fn new(cap: usize) -> Self {
        EventQueue {
            buf: Mutex::new(VecDeque::new()),
            cap,
        }
    }

    fn is_progress(v: &Value) -> bool {
        v.get("type").and_then(|t| t.as_str()) == Some("task-progress")
    }

    /// Push with the gate-0020 overflow policy: never exceed `cap`; when
    /// full evict the oldest `task-progress` entry first; if only
    /// membership/state events remain, drop an incoming progress event and
    /// only then evict the oldest entry overall (membership wins).
    fn push(&self, v: Value) {
        let mut q = self.buf.lock().unwrap();
        if q.len() < self.cap {
            q.push_back(v);
            return;
        }
        if let Some(i) = q.iter().position(Self::is_progress) {
            q.remove(i);
            q.push_back(v);
        } else if Self::is_progress(&v) {
            // full of membership events — progress is droppable
        } else {
            q.pop_front();
            q.push_back(v);
        }
    }

    fn drain(&self) -> Vec<Value> {
        self.buf.lock().unwrap().drain(..).collect()
    }
}

fn spawn_drainer(
    stop: Arc<AtomicBool>,
    rx: Receiver<Event>,
    queue: Arc<EventQueue>,
) -> JoinHandle<()> {
    std::thread::spawn(move || loop {
        if stop.load(Ordering::Relaxed) {
            break;
        }
        match rx.recv_timeout(Duration::from_millis(50)) {
            Ok(evt) => queue.push(vdm_rpc::event_payload(&evt)),
            Err(RecvTimeoutError::Timeout) => continue,
            Err(RecvTimeoutError::Disconnected) => break,
        }
    })
}

/// One engine instance handed to Kotlin as a `jlong` (`Box::into_raw`).
/// All fields are `Arc`/`Mutex`/atomics — the handle is `Send + Sync` and
/// every JNI entry point takes a shared reference; `destroy_handle` takes
/// it back by value exactly once (single-owner contract: `NativeEngine`).
pub struct EngineHandle {
    engine: Arc<Engine>,
    stop: Arc<AtomicBool>,
    queue: Arc<EventQueue>,
    drainer: Mutex<Option<JoinHandle<()>>>,
}

fn config_err(msg: &str, e: &str) -> String {
    format!("{}: {}", msg, e)
}

/// Build an engine from vdm-jni's own config schema (camelCase-tolerant,
/// unknown keys ignored). `downloadDir` (or `download_dir`) is REQUIRED:
/// the engine's default is the OS-temp dir, which is unwritable on Android,
/// so a missing value is a loud init failure — never a silent broken
/// default. The dir is validated (create + write probe) before the engine
/// is constructed.
pub fn new_handle(config_json: &[u8]) -> Result<EngineHandle, String> {
    let v: Value = serde_json::from_slice(config_json)
        .map_err(|e| config_err("config parse error", &e.to_string()))?;
    let dir = v
        .get("downloadDir")
        .and_then(|x| x.as_str())
        .or_else(|| v.get("download_dir").and_then(|x| x.as_str()))
        .ok_or_else(|| "config requires downloadDir".to_string())?
        .to_string();
    let path = Path::new(&dir).to_path_buf();
    std::fs::create_dir_all(&path)
        .map_err(|e| config_err("downloadDir unusable", &e.to_string()))?;
    let probe = path.join(".vdm-jni-probe");
    std::fs::write(&probe, b"probe")
        .map_err(|e| config_err("downloadDir not writable", &e.to_string()))?;
    let _ = std::fs::remove_file(&probe);
    let cfg = EngineConfig {
        download_dir: path,
        ..Default::default()
    };
    let engine = Engine::new(cfg);
    let stop = Arc::new(AtomicBool::new(false));
    let rx = engine.subscribe();
    let queue = Arc::new(EventQueue::new(8192));
    let drainer = spawn_drainer(stop.clone(), rx, queue.clone());
    Ok(EngineHandle {
        engine,
        stop,
        queue,
        drainer: Mutex::new(Some(drainer)),
    })
}

fn jni_error(id: Value, code: i64, message: &str) -> Vec<u8> {
    serde_json::to_vec(&json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": { "code": code, "message": message }
    }))
    .unwrap()
}

/// Ferry a raw JSON-RPC 2.0 request body to [`vdm_rpc::dispatch`] and
/// return the serialized response. The one in-process guard: `queue.set`
/// with `onQueueDrained` (the scheduler would later run it via `sh -c`).
pub fn ferry(h: &EngineHandle, body: &[u8]) -> Vec<u8> {
    if let Ok(req) = serde_json::from_slice::<Value>(body) {
        if req.get("method").and_then(|m| m.as_str()) == Some("queue.set")
            && req
                .get("params")
                .map(|p| p.get("onQueueDrained").is_some())
                .unwrap_or(false)
        {
            let id = req.get("id").cloned().unwrap_or(Value::Null);
            return jni_error(
                id,
                -32600,
                "onQueueDrained is disabled in the Android engine (sh -c spawn semantics are desktop-only)",
            );
        }
    }
    let resp = dispatch(&h.engine, body, &h.stop);
    serde_json::to_vec(&resp).unwrap()
}

/// The drainer's buffered events as a JSON array (`[]` when quiet).
pub fn poll_events(h: &EngineHandle) -> Vec<u8> {
    serde_json::to_vec(&Value::Array(h.queue.drain())).unwrap()
}

/// The shutdown oracle: set by `daemon.shutdown` (via dispatch) and by
/// `destroy_handle`. The Kotlin poll loop exits on this — the RPC reply
/// alone is not trusted.
pub fn is_stopped(h: &EngineHandle) -> bool {
    h.stop.load(Ordering::Relaxed)
}

/// Tear an engine down: stop the drainer, shut the engine down, join the
/// drainer thread. Consumes the handle (the JNI `destroy` does the
/// `Box::from_raw`); issuing destroy twice is a caller bug prevented by
/// the single-owner contract and witnessed on the Kotlin side.
pub fn destroy_handle(h: EngineHandle) {
    h.stop.store(true, Ordering::Relaxed);
    h.engine.shutdown();
    if let Some(t) = h.drainer.lock().unwrap().take() {
        let _ = t.join();
    }
}

/// Shared semantic version reported over RPC (`daemon.info` parity).
pub fn version() -> &'static str {
    vdm_core::VERSION
}

// ---------------------------------------------------------------------------
// JNI skins (com.velocitydm.shared.engine.VdmNative). Byte-array ABI; every
// body is catch_unwind-guarded — a panic never crosses the FFI boundary.
// ---------------------------------------------------------------------------

fn panic_bytes() -> Vec<u8> {
    jni_error(Value::Null, -32603, "jni panic")
}

fn read_env<'e>(env: &mut JNIEnv<'e>, arr: &JByteArray) -> Result<Vec<u8>, String> {
    env.convert_byte_array(arr)
        .map_err(|e| format!("jni read: {}", e))
}

fn write_env<'local>(env: &mut JNIEnv<'local>, bytes: &[u8]) -> JByteArray<'local> {
    match env.byte_array_from_slice(bytes) {
        Ok(a) => a,
        Err(_) => {
            // allocation failure: surface an in-band error instead of
            // returning a null array the JVM would turn into NPE
            let fallback = panic_bytes();
            env.byte_array_from_slice(&fallback)
                .expect("fallback error array allocation")
        }
    }
}

/// `init(configJson: ByteArray): Long` — 0 never returned on success; an
/// invalid config throws `IllegalStateException` with the reason (fail
/// loud, no silent OS-temp default).
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_init<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject,
    config: JByteArray,
) -> jlong {
    let r: Result<jlong, String> = catch_unwind(AssertUnwindSafe(|| {
        let cfg = read_env(&mut env, &config)?;
        let h = new_handle(&cfg)?;
        Ok(Box::into_raw(Box::new(h)) as jlong)
    }))
    .unwrap_or_else(|_| Err("jni panic".to_string()));
    match r {
        Ok(v) => v,
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalStateException", &e);
            0
        }
    }
}

fn with_handle<'local>(
    env: &mut JNIEnv<'local>,
    handle: jlong,
    f: impl FnOnce(&EngineHandle) -> Vec<u8>,
) -> JByteArray<'local> {
    let out = if handle == 0 {
        jni_error(Value::Null, -32603, "null engine handle")
    } else {
        catch_unwind(AssertUnwindSafe(|| {
            // SAFETY: the jlong is a live Box::into_raw pointer owned by
            // exactly one NativeEngine (single-owner contract); every call
            // takes a shared reference only.
            let h = unsafe { &*(handle as *const EngineHandle) };
            f(h)
        }))
        .unwrap_or_else(|_| panic_bytes())
    };
    write_env(env, &out)
}

/// `call(handle: Long, requestJson: ByteArray): ByteArray` — the dispatch
/// ferry.
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_call<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject,
    handle: jlong,
    request: JByteArray,
) -> JByteArray<'local> {
    let body = match catch_unwind(AssertUnwindSafe(|| read_env(&mut env, &request)))
        .unwrap_or_else(|_| Err("jni panic".to_string()))
    {
        Ok(b) => b,
        Err(e) => {
            let out = jni_error(Value::Null, -32603, &e);
            return write_env(&mut env, &out);
        }
    };
    with_handle(&mut env, handle, |h| ferry(h, &body))
}

/// `pollEvents(handle: Long): ByteArray` — buffered events as a JSON array.
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_pollEvents<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject,
    handle: jlong,
) -> JByteArray<'local> {
    with_handle(&mut env, handle, poll_events)
}

/// `isStopped(handle: Long): Boolean` — the shutdown oracle.
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_isStopped(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) -> jboolean {
    if handle == 0 {
        return JNI_TRUE;
    }
    // SAFETY: see `with_handle`.
    let h = unsafe { &*(handle as *const EngineHandle) };
    if catch_unwind(AssertUnwindSafe(|| is_stopped(h))).unwrap_or(true) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// `destroy(handle: Long)` — exactly-once teardown; best effort (never
/// throws; a second call is a caller bug prevented by the Kotlin contract).
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_destroy(
    _env: JNIEnv,
    _this: JObject,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: exactly-once Box::from_raw by the single owner.
    let h = unsafe { Box::from_raw(handle as *mut EngineHandle) };
    let _ = catch_unwind(AssertUnwindSafe(|| destroy_handle(*h)));
}

/// `version(): ByteArray` — e.g. "1.0.0".
#[no_mangle]
pub extern "system" fn Java_com_velocitydm_shared_engine_VdmNative_version<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject,
) -> JByteArray<'local> {
    let out = catch_unwind(AssertUnwindSafe(|| version().as_bytes().to_vec()))
        .unwrap_or_else(|_| panic_bytes());
    write_env(&mut env, &out)
}

// ---------------------------------------------------------------------------
// Tests: the pure ferry layer, JVM-free (they run in the 3 required Test
// jobs on Linux/Windows/macOS).
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::io::{Read, Write};
    use std::net::TcpListener;

    fn tmpdir(tag: &str) -> std::path::PathBuf {
        let d = std::env::temp_dir().join(format!("vdm-jni-test-{}-{}", tag, std::process::id()));
        std::fs::create_dir_all(&d).unwrap();
        d
    }

    fn handle_in(dir: &Path) -> EngineHandle {
        new_handle(json!({ "downloadDir": dir }).to_string().as_bytes()).expect("handle")
    }

    fn call(h: &EngineHandle, req: Value) -> Value {
        let raw = ferry(h, req.to_string().as_bytes());
        serde_json::from_slice(&raw).unwrap()
    }

    /// Minimal concurrent HTTP server: serves `body` on every request
    /// (HEAD-aware: no body on HEAD responses — the engine probes with
    /// HEAD first, then opens NEW connections for the ranged GET and the
    /// download itself, so each accepted connection gets its own thread).
    fn spawn_server(body: &'static [u8]) -> (String, std::thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let t = std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut s = match stream {
                    Ok(s) => s,
                    Err(_) => return,
                };
                std::thread::spawn(move || {
                    let mut buf = [0u8; 8192];
                    loop {
                        let mut head = Vec::new();
                        let n = match s.read(&mut buf) {
                            Ok(0) => break,
                            Ok(n) => n,
                            Err(_) => break,
                        };
                        head.extend_from_slice(&buf[..n]);
                        if head.windows(4).any(|w| w == b"\r\n\r\n") {
                            // the engine probes with HEAD first (task.rs
                            // probe): a body on a HEAD response would
                            // desync keep-alive
                            let is_head = head.starts_with(b"HEAD");
                            let _ = s.write_all(
                                format!(
                                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n",
                                    body.len()
                                )
                                .as_bytes(),
                            );
                            if !is_head {
                                let _ = s.write_all(body);
                            }
                            let _ = s.flush();
                            if head.windows(9).any(|w| w == b"close\r\n\r\n") {
                                break;
                            }
                        }
                    }
                });
            }
        });
        (format!("http://{}/f.bin", addr), t)
    }

    #[test]
    fn version_matches_core() {
        assert_eq!(version(), vdm_core::VERSION);
        assert!(!version().is_empty());
    }

    fn expect_err(r: Result<EngineHandle, String>) -> String {
        match r {
            Ok(_) => panic!("expected an init error"),
            Err(e) => e,
        }
    }

    #[test]
    fn init_requires_download_dir() {
        let e = expect_err(new_handle(b"{}"));
        assert!(e.contains("downloadDir"), "got: {e}");
    }

    #[test]
    fn init_accepts_snake_case() {
        let d = tmpdir("snake");
        assert!(new_handle(json!({ "download_dir": d }).to_string().as_bytes()).is_ok());
    }

    #[test]
    fn init_rejects_unwritable_dir() {
        // a FILE where a directory is required: create_dir_all must fail
        let d = tmpdir("file");
        let f = d.join("iamafile");
        std::fs::write(&f, b"x").unwrap();
        let e = expect_err(new_handle(
            json!({ "downloadDir": f }).to_string().as_bytes(),
        ));
        assert!(e.contains("unusable"), "got: {e}");
    }

    #[test]
    fn init_rejects_malformed_config() {
        assert!(new_handle(b"not json").is_err());
    }

    #[test]
    fn ferry_ping_and_info() {
        let d = tmpdir("ping");
        let h = handle_in(&d);
        let pong = call(&h, json!({"jsonrpc":"2.0","id":1,"method":"daemon.ping"}));
        assert_eq!(pong["result"], json!("pong"));
        let info = call(&h, json!({"jsonrpc":"2.0","id":2,"method":"daemon.info"}));
        assert_eq!(info["result"]["version"], json!(version()));
        assert!(info["result"]["features"]
            .as_array()
            .unwrap()
            .iter()
            .any(|f| f == "http"));
        destroy_handle(h);
    }

    #[test]
    fn ferry_error_envelopes() {
        let d = tmpdir("errs");
        let h = handle_in(&d);
        // malformed JSON
        let raw = ferry(&h, b"{ nope");
        let v: Value = serde_json::from_slice(&raw).unwrap();
        assert_eq!(v["error"]["code"], json!(-32700));
        // unknown method
        let v = call(&h, json!({"jsonrpc":"2.0","id":1,"method":"nope.nothing"}));
        assert_eq!(v["error"]["code"], json!(-32601));
        // get without id
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"downloads.get","params":{}}),
        );
        assert_eq!(v["error"]["code"], json!(-32002));
        // get unknown task
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"downloads.get","params":{"id":999}}),
        );
        assert_eq!(v["error"]["code"], json!(-32001));
        destroy_handle(h);
    }

    #[test]
    fn ferry_blocks_on_queue_drained() {
        let d = tmpdir("queueblock");
        let h = handle_in(&d);
        // the hard block
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"queue.set","params":{"onQueueDrained":"reboot"}}),
        );
        assert_eq!(v["error"]["code"], json!(-32600));
        assert!(v["error"]["message"]
            .as_str()
            .unwrap()
            .contains("onQueueDrained"));
        // queue.set without it still works
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":2,"method":"queue.set","params":{"maxActive":5}}),
        );
        assert_eq!(v["result"], json!(true));
        let cfg = call(&h, json!({"jsonrpc":"2.0","id":3,"method":"queue.get"}));
        assert_eq!(cfg["result"]["maxActive"], json!(5));
        assert_eq!(cfg["result"]["onQueueDrained"], json!(null));
        destroy_handle(h);
    }

    #[test]
    fn ferry_add_rejects_magnet_url_and_addtorrent_accepts_it() {
        let d = tmpdir("magnet");
        let h = handle_in(&d);
        // downloads.add rejects non-http(s) schemes cleanly
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"downloads.add","params":{"url":"magnet:?xt=urn:btih:aaaaaaaa"}}),
        );
        assert_eq!(v["error"]["code"], json!(-32003));
        // downloads.addTorrent accepts a magnet at parse level (id returned;
        // metadata fetch runs in background and cannot be witnessed here)
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":2,"method":"downloads.addTorrent",
                   "params":{"magnet":"magnet:?xt=urn:btih:53426d36b5fa8b0f2b4e6e2b4a2d5e6f8b0f2b4e&dn=t"}}),
        );
        assert!(v["result"]["id"].as_u64().is_some(), "got: {v}");
        destroy_handle(h);
    }

    #[test]
    fn poll_events_empty_then_add_shapes() {
        let d = tmpdir("events");
        let h = handle_in(&d);
        // quiet handle drains to []
        assert_eq!(poll_events(&h), b"[]");
        // end-to-end: a real HTTP download through the ferry
        let (url, _server) = spawn_server(b"velocitydm-jni-e2e-body");
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"downloads.add","params":{"url": url}}),
        );
        let id = v["result"]["id"].as_u64().expect("add id");
        // poll until completed (10 s budget; the body is tiny)
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        let mut saw_added = false;
        let mut saw_completed = false;
        while std::time::Instant::now() < deadline {
            let evts: Vec<Value> = serde_json::from_slice(&poll_events(&h)).unwrap();
            for e in &evts {
                match e["type"].as_str().unwrap_or("") {
                    "task-added" => {
                        assert_eq!(e["id"], json!(id));
                        saw_added = true;
                    }
                    "task-completed" => {
                        assert_eq!(e["id"], json!(id));
                        saw_completed = true;
                    }
                    "task-progress" => assert_eq!(e["id"], json!(id)),
                    "task-failed" => {
                        panic!("download failed: {}", e["error"]);
                    }
                    _ => {}
                }
            }
            if saw_added && saw_completed {
                break;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        assert!(saw_added, "task-added never observed");
        assert!(saw_completed, "task-completed never observed");
        // the list shows the completed row with the right size
        let list = call(
            &h,
            json!({"jsonrpc":"2.0","id":2,"method":"downloads.list"}),
        );
        let row = list["result"]
            .as_array()
            .unwrap()
            .iter()
            .find(|r| r["id"] == json!(id))
            .expect("row");
        assert_eq!(row["state"], json!("completed"));
        assert_eq!(row["size"], json!(b"velocitydm-jni-e2e-body".len() as u64));
        // the file landed in the configured dir
        assert!(d.join("f.bin").exists(), "file missing");
        destroy_handle(h);
    }

    #[test]
    fn shutdown_sets_stop_and_destroy_joins() {
        let d = tmpdir("shutdown");
        let h = handle_in(&d);
        assert!(!is_stopped(&h));
        let v = call(
            &h,
            json!({"jsonrpc":"2.0","id":1,"method":"daemon.shutdown"}),
        );
        assert_eq!(v["result"], json!(true));
        assert!(is_stopped(&h));
        // destroy is exactly-once teardown; joining proves the drainer exits
        destroy_handle(h);
    }

    #[test]
    fn queue_overflow_prefers_membership() {
        let q = EventQueue::new(4);
        for _ in 0..4 {
            q.push(json!({"type":"task-progress","id":1}));
        }
        q.push(json!({"type":"task-removed","id":1}));
        let drained = q.drain();
        assert_eq!(drained.len(), 4);
        // the membership event survived; the oldest progress was evicted
        assert!(drained.iter().any(|e| e["type"] == json!("task-removed")));
        assert_eq!(
            drained
                .iter()
                .filter(|e| e["type"] == json!("task-progress"))
                .count(),
            3
        );
        // full of membership events + incoming progress → progress dropped
        let q = EventQueue::new(2);
        q.push(json!({"type":"task-added","id":1}));
        q.push(json!({"type":"task-removed","id":2}));
        q.push(json!({"type":"task-progress","id":3}));
        let drained = q.drain();
        assert!(drained.iter().all(|e| e["type"] != json!("task-progress")));
        assert_eq!(drained.len(), 2);
        // full of membership events + incoming membership → oldest evicted
        let q = EventQueue::new(2);
        q.push(json!({"type":"task-added","id":1}));
        q.push(json!({"type":"task-removed","id":2}));
        q.push(json!({"type":"task-completed","id":3}));
        let drained = q.drain();
        assert_eq!(drained.len(), 2);
        assert!(drained.iter().any(|e| e["type"] == json!("task-completed")));
    }
}
