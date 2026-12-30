//! JNI entry points for `io.github.stopthinkingman.kirok.network.stt.ondevice.TinyAsr`. Panics become 0 or null.

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;

use crate::tiny::{lines, Tiny};

/// Handle for the calls below, or 0 when a file cannot be read.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_TinyAsr_nativeLoad(
    mut env: JNIEnv,
    _class: JClass,
    model: JString,
    vad: JString,
    threads: jint,
) -> jlong {
    let (Ok(model), Ok(vad)) = (env.get_string(&model).map(String::from), env.get_string(&vad).map(String::from)) else {
        return 0;
    };
    catch_unwind(|| Tiny::load(model.as_ref(), vad.as_ref(), threads.clamp(1, 8) as usize).ok())
        .ok()
        .flatten()
        .map_or(0, |t| Box::into_raw(Box::new(t)) as jlong)
}

/// The words of one segment as [lines], or null when it could not be read.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_TinyAsr_nativeSegment(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    samples: JFloatArray,
) -> jstring {
    let null = std::ptr::null_mut();
    let Ok(n) = env.get_array_length(&samples) else { return null };
    let mut pcm = vec![0f32; n as usize];
    if handle == 0 || env.get_float_array_region(&samples, 0, &mut pcm).is_err() {
        return null;
    }
    // SAFETY: the handle came from nativeLoad and is live until nativeFree; the Kotlin side calls from one thread.
    let tiny = unsafe { &*(handle as *const Tiny) };
    match catch_unwind(AssertUnwindSafe(|| tiny.segment(&pcm).map(|w| lines(&w)))) {
        Ok(Ok(s)) => env.new_string(s).map_or(null, |s| s.into_raw()),
        _ => null,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_TinyAsr_nativeFree(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: the handle came from nativeLoad and is freed exactly once by the Kotlin wrapper.
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(handle as *mut Tiny) })));
    }
}
