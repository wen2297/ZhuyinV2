use jni::objects::{JByteArray, JClass, JIntArray};
use jni::sys::{jboolean, jbyteArray, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Arc;
use zhuyin_core::{
    snapshot_into_binary, DecodeSnapshot, DecoderEngine, LayoutId, SpatialChoice, SpatialKeyChoice,
    StaticLexicon,
};

struct NativeHandle {
    engine: DecoderEngine,
    snapshot_buf: Vec<u8>,
}

fn to_utf8_byte_array<'local>(env: &JNIEnv<'local>, s: &str) -> jbyteArray {
    match env.byte_array_from_slice(s.as_bytes()) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn to_snapshot_bytes<'local>(
    env: &JNIEnv<'local>,
    snap: &DecodeSnapshot,
    buf: &mut Vec<u8>,
) -> jbyteArray {
    snapshot_into_binary(snap, buf);
    match env.byte_array_from_slice(buf) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn read_utf8_bytes<'local>(env: &JNIEnv<'local>, arr: &JByteArray<'local>) -> Option<String> {
    let bytes = env.convert_byte_array(arr).ok()?;
    String::from_utf8(bytes).ok()
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeCreateFromFd<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    fd: jint,
    offset: jlong,
    length: jlong,
    layout_id: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        if fd < 0 || offset < 0 || length <= 0 {
            return 0;
        }
        #[cfg(unix)]
        {
            match StaticLexicon::from_fd(fd, offset as u64, length as usize) {
                Ok(lexicon) => {
                    let engine =
                        DecoderEngine::new(Arc::new(lexicon), LayoutId::from_u8(layout_id as u8));
                    let boxed = Box::new(NativeHandle {
                        engine,
                        snapshot_buf: Vec::with_capacity(1024),
                    });
                    Box::into_raw(boxed) as jlong
                }
                Err(_) => 0,
            }
        }
        #[cfg(not(unix))]
        {
            0
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeCreateFromPath<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    path_utf8: JByteArray<'local>,
    layout_id: jint,
) -> jlong {
    catch_unwind(AssertUnwindSafe(|| {
        let Some(path) = read_utf8_bytes(&env, &path_utf8) else {
            return 0;
        };
        match StaticLexicon::from_file(path) {
            Ok(lexicon) => {
                let engine =
                    DecoderEngine::new(Arc::new(lexicon), LayoutId::from_u8(layout_id as u8));
                let boxed = Box::new(NativeHandle {
                    engine,
                    snapshot_buf: Vec::with_capacity(1024),
                });
                Box::into_raw(boxed) as jlong
            }
            Err(_) => 0,
        }
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeDestroy<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            unsafe {
                let _ = Box::from_raw(handle as *mut NativeHandle);
            }
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeSetLayout<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    layout_id: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        h.engine.set_layout(LayoutId::from_u8(layout_id as u8));
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeSetPrivateMode<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    enabled: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            let h = unsafe { &mut *(handle as *mut NativeHandle) };
            h.engine.set_private_mode(enabled != JNI_FALSE);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeSetLeftContext<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    text_utf8: JByteArray<'local>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let text = read_utf8_bytes(&env, &text_utf8).unwrap_or_default();
        h.engine.set_left_context(&text);
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushFuzzyKey<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    key_byte: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        h.engine.push_fuzzy_key((key_byte & 0xFF) as u8);
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushExactSymbol<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sym_id: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        h.engine.push_exact_symbol((sym_id & 0xFF) as u8);
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeCycleTone<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let _ = h.engine.cycle_tone();
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushTone<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    tone: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let _ = h.engine.push_tone((tone & 0xFF) as u8);
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeBackspace<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let _ = h.engine.pop_token();
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeCommitCandidate<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    text_utf8: JByteArray<'local>,
    consumed_tokens: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let text = read_utf8_bytes(&env, &text_utf8).unwrap_or_default();
        h.engine
            .commit_candidate(&text, consumed_tokens.max(0) as usize);
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeSetFocusSpan<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    start_token: jint,
    end_token: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        if start_token < 0 || end_token <= start_token {
            h.engine.clear_focus_span();
        } else {
            let _ = h
                .engine
                .set_focus_span(start_token as usize, end_token as usize);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeLockSpan<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    start_token: jint,
    end_token: jint,
    text_utf8: JByteArray<'local>,
    reading_utf8: JByteArray<'local>,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let text = read_utf8_bytes(&env, &text_utf8).unwrap_or_default();
        let reading = read_utf8_bytes(&env, &reading_utf8).unwrap_or_default();
        if start_token >= 0 && end_token > start_token {
            let _ = h
                .engine
                .lock_span(start_token as usize, end_token as usize, &text, &reading);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeLockHeadSyllable<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    syllable_id: jint,
    end_token: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        if syllable_id < 0 || end_token <= 0 {
            h.engine.clear_head_syllable_lock();
        } else {
            let _ = h
                .engine
                .lock_head_syllable(syllable_id as u16, end_token as usize);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeForgetCandidate<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    text_utf8: JByteArray<'local>,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let text = read_utf8_bytes(&env, &text_utf8).unwrap_or_default();
        let _ = h.engine.forget_candidate(&text);
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeExportPersonalJson<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        h.engine.personal_lexicon_mut().prune_decayed();
        let json = h.engine.export_personal_json();
        h.engine.personal_lexicon_mut().clear_dirty();
        to_utf8_byte_array(&env, &json)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeImportPersonalJson<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    json_utf8: JByteArray<'local>,
    replace: jboolean,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return -1;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let Some(json) = read_utf8_bytes(&env, &json_utf8) else {
            return -1;
        };
        match h.engine.import_personal_json(&json, replace != JNI_FALSE) {
            Ok(count) => count as jint,
            Err(_) => -1,
        }
    }))
    .unwrap_or(-1)
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeClear<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        h.engine.clear();
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeIsLoaded<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}

/// Mutate-only key op for burst coalescing: advance decoder state without
/// paying for a snapshot decode whose result would be dropped as stale.
/// op: 0=fuzzy key, 1=exact symbol, 2=tone, 3=cycle tone, 4=backspace.
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeMutateOnly<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    op: jint,
    arg: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        match op {
            0 => { h.engine.push_fuzzy_key((arg & 0xFF) as u8); }
            1 => { h.engine.push_exact_symbol((arg & 0xFF) as u8); }
            2 => { let _ = h.engine.push_tone((arg & 0xFF) as u8); }
            3 => { let _ = h.engine.cycle_tone(); }
            4 => { let _ = h.engine.pop_token(); }
            _ => {}
        }
    }));
}

fn read_spatial_choices<'local>(
    env: &JNIEnv<'local>,
    sym_ids: &JIntArray<'local>,
    log_probs: &JIntArray<'local>,
    count: jint,
) -> Vec<SpatialChoice> {
    let n = (count.clamp(0, 4)) as usize;
    if n == 0 {
        return Vec::new();
    }
    let mut syms = vec![0i32; n];
    let mut probs = vec![0i32; n];
    if env.get_int_array_region(sym_ids, 0, &mut syms).is_err()
        || env.get_int_array_region(log_probs, 0, &mut probs).is_err()
    {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        if (0..37).contains(&syms[i]) {
            out.push(SpatialChoice {
                sym_id: syms[i] as u8,
                log_prob_milli: probs[i].clamp(i16::MIN as i32, 0) as i16,
            });
        }
    }
    out
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushSpatial41<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sym_ids: JIntArray<'local>,
    log_probs: JIntArray<'local>,
    count: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let choices = read_spatial_choices(&env, &sym_ids, &log_probs, count);
        if !choices.is_empty() {
            h.engine.push_spatial_41(&choices);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeMutateSpatial41Only<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sym_ids: JIntArray<'local>,
    log_probs: JIntArray<'local>,
    count: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let choices = read_spatial_choices(&env, &sym_ids, &log_probs, count);
        if !choices.is_empty() {
            h.engine.push_spatial_41(&choices);
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeRevertRecentCommit<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jboolean {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return JNI_FALSE;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        if h.engine.revert_recent_commit() {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }))
    .unwrap_or(JNI_FALSE)
}

fn read_spatial_key_choices<'local>(
    env: &JNIEnv<'local>,
    key_bytes: &JIntArray<'local>,
    log_probs: &JIntArray<'local>,
    count: jint,
) -> Vec<SpatialKeyChoice> {
    let n = (count.clamp(0, 4)) as usize;
    if n == 0 {
        return Vec::new();
    }
    let mut keys = vec![0i32; n];
    let mut probs = vec![0i32; n];
    if env.get_int_array_region(key_bytes, 0, &mut keys).is_err()
        || env.get_int_array_region(log_probs, 0, &mut probs).is_err()
    {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(n);
    for i in 0..n {
        if (0..128).contains(&keys[i]) {
            out.push(SpatialKeyChoice {
                key_byte: keys[i] as u8,
                log_prob_milli: probs[i].clamp(i16::MIN as i32, 0) as i16,
            });
        }
    }
    out
}

/// Nine-grid edge-touch spatial distribution (primary fuzzy key + neighbor
/// keys with Gaussian log-probs) into the joint Spatial x LM lattice.
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushSpatialKey<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    key_bytes: JIntArray<'local>,
    log_probs: JIntArray<'local>,
    count: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let choices = read_spatial_key_choices(&env, &key_bytes, &log_probs, count);
        if !choices.is_empty() {
            h.engine.push_spatial_key(&choices);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeMutateSpatialKeyOnly<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    key_bytes: JIntArray<'local>,
    log_probs: JIntArray<'local>,
    count: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let choices = read_spatial_key_choices(&env, &key_bytes, &log_probs, count);
        if !choices.is_empty() {
            h.engine.push_spatial_key(&choices);
        }
    }));
}

/// Phase 3B: On-demand snapshot fetch (e.g. expanding from fast topK=12 to full topK=72
/// only when the user opens the expanded candidate grid or scrolls past the fast strip).
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeGetSnapshot<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

/// Phase 3B: Pre-faults hot mmap pages into RAM off the main thread right after initialization.
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeWarmUp<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            let h = unsafe { &*(handle as *const NativeHandle) };
            h.engine.warm_up();
        }
    }));
}

/// Phase 4: Next-word prediction after a word commit (returns newline-delimited UTF-8 words).
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePredictNextWords<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    prev_word_utf8: JByteArray<'local>,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 || top_k <= 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &*(handle as *const NativeHandle) };
        let Some(prev) = read_utf8_bytes(&env, &prev_word_utf8) else {
            return std::ptr::null_mut();
        };
        let words = h.engine.predict_next_words(&prev, (top_k as usize).min(16));
        if words.is_empty() {
            return std::ptr::null_mut();
        }
        let joined = words.join("\n");
        to_utf8_byte_array(&env, &joined)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[inline]
fn unpack_spatial_41(ids_packed: jlong, probs_packed: jlong, count: jint) -> ([SpatialChoice; 4], usize) {
    let mut out = [SpatialChoice {
        sym_id: 0,
        log_prob_milli: 0,
    }; 4];
    let n = count.clamp(0, 4) as usize;
    let ids = ids_packed as u64;
    let probs = probs_packed as u64;
    let mut valid = 0usize;
    for i in 0..n {
        let sym = ((ids >> (i * 8)) & 0xFF) as u8;
        let lp = ((probs >> (i * 16)) & 0xFFFF) as u16 as i16;
        if sym < 37 {
            out[valid] = SpatialChoice {
                sym_id: sym,
                log_prob_milli: lp.min(0),
            };
            valid += 1;
        }
    }
    (out, valid)
}

#[inline]
fn unpack_spatial_key(
    ids_packed: jlong,
    probs_packed: jlong,
    count: jint,
) -> ([SpatialKeyChoice; 4], usize) {
    let mut out = [SpatialKeyChoice {
        key_byte: 0,
        log_prob_milli: 0,
    }; 4];
    let n = count.clamp(0, 4) as usize;
    let ids = ids_packed as u64;
    let probs = probs_packed as u64;
    let mut valid = 0usize;
    for i in 0..n {
        let kb = ((ids >> (i * 8)) & 0xFF) as u8;
        let lp = ((probs >> (i * 16)) & 0xFFFF) as u16 as i16;
        if kb < 128 {
            out[valid] = SpatialKeyChoice {
                key_byte: kb,
                log_prob_milli: lp.min(0),
            };
            valid += 1;
        }
    }
    (out, valid)
}

/// Phase 5: Zero-allocation bit-packed 41-key spatial touch push (up to 4 choices in two jlongs).
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushSpatial41Packed<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    ids_packed: jlong,
    probs_packed: jlong,
    count: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let (choices, n) = unpack_spatial_41(ids_packed, probs_packed, count);
        if n > 0 {
            h.engine.push_spatial_41(&choices[..n]);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeMutateSpatial41PackedOnly<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    ids_packed: jlong,
    probs_packed: jlong,
    count: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let (choices, n) = unpack_spatial_41(ids_packed, probs_packed, count);
        if n > 0 {
            h.engine.push_spatial_41(&choices[..n]);
        }
    }));
}

/// Phase 5: Zero-allocation bit-packed nine-grid spatial touch push (up to 4 choices in two jlongs).
#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativePushSpatialKeyPacked<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    ids_packed: jlong,
    probs_packed: jlong,
    count: jint,
    session_id: jlong,
    top_k: jint,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return std::ptr::null_mut();
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let (choices, n) = unpack_spatial_key(ids_packed, probs_packed, count);
        if n > 0 {
            h.engine.push_spatial_key(&choices[..n]);
        }
        let snap = h.engine.snapshot(session_id as u64, top_k.max(1) as usize);
        to_snapshot_bytes(&env, &snap, &mut h.snapshot_buf)
    }))
    .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_zhuyinv2_ime_bridge_NativeDecoderBridge_nativeMutateSpatialKeyPackedOnly<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    ids_packed: jlong,
    probs_packed: jlong,
    count: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle == 0 {
            return;
        }
        let h = unsafe { &mut *(handle as *mut NativeHandle) };
        let (choices, n) = unpack_spatial_key(ids_packed, probs_packed, count);
        if n > 0 {
            h.engine.push_spatial_key(&choices[..n]);
        }
    }));
}
