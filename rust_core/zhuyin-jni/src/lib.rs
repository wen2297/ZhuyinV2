use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jbyteArray, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Arc;
use zhuyin_core::{snapshot_to_json, DecoderEngine, LayoutId, StaticLexicon};

struct NativeHandle {
    engine: DecoderEngine,
}

fn to_utf8_byte_array<'local>(env: &JNIEnv<'local>, s: &str) -> jbyteArray {
    match env.byte_array_from_slice(s.as_bytes()) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn read_utf8_bytes<'local>(env: &JNIEnv<'local>, arr: &JByteArray<'local>) -> Option<String> {
    let bytes = env.convert_byte_array(arr).ok()?;
    String::from_utf8(bytes).ok()
}

/// Initialize engine via zero-copy `mmap` directly on an Android AssetFileDescriptor fd.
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
                    let boxed = Box::new(NativeHandle { engine });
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

/// Initialize engine via zero-copy `mmap` from a UTF-8 file path byte array (no ModifiedUTF8).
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
                let boxed = Box::new(NativeHandle { engine });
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
    }))
    .unwrap_or(std::ptr::null_mut())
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
        let json = snapshot_to_json(&h.engine.snapshot(session_id as u64, top_k.max(1) as usize));
        to_utf8_byte_array(&env, &json)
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
