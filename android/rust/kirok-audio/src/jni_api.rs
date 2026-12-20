//! JNI entry points for `io.github.stopthinkingman.kirok.network.stt.ondevice.RustAudio`.
//!
//! File descriptors: the Kotlin side keeps owning its ParcelFileDescriptor; each call that needs the file `dup`s
//! the fd and owns only that duplicate, so nothing here closes a PFD-owned fd (fdsan). Duplicates share the file
//! offset, so probe and open both rewind first.
//!
//! Every entry point catches panics: a panic turns into an error code and the app falls back to MediaCodec (or
//! fails the job, if samples were already handed out).

use std::fs::File;
use std::os::fd::FromRawFd;
use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JByteBuffer, JClass};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;

use crate::{probe, Decoder};

fn dup_file(fd: jint) -> Option<File> {
    if fd < 0 {
        return None;
    }
    // SAFETY: `dup` returns a new descriptor that this File then owns and closes.
    let d = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 0) };
    if d < 0 {
        None
    } else {
        Some(unsafe { File::from_raw_fd(d) })
    }
}

/// 1 = this core decodes the file, 0 = not supported (use MediaCodec), -1 = error.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_RustAudio_nativeProbe(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jint {
    catch_unwind(|| match dup_file(fd) {
        Some(f) => match probe(f) {
            Ok(()) => 1,
            Err(_) => 0,
        },
        None => -1,
    })
    .unwrap_or(-1)
}

/// Handle for [nativeRead], or 0 when the file cannot be opened here.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_RustAudio_nativeOpen(
    _env: JNIEnv,
    _class: JClass,
    fd: jint,
) -> jlong {
    catch_unwind(|| {
        dup_file(fd)
            .and_then(|f| Decoder::open(f).ok())
            .map(|d| Box::into_raw(Box::new(d)) as jlong)
            .unwrap_or(0)
    })
    .unwrap_or(0)
}

/// Fills the direct buffer (native-order float32) with 16 kHz mono samples. Returns the number of samples, which
/// is less than the buffer holds only at the end of the stream (0 = end), or -1 on a decode error.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_RustAudio_nativeRead(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
) -> jint {
    if handle == 0 {
        return -1;
    }
    let (ptr, cap) = match (env.get_direct_buffer_address(&buffer), env.get_direct_buffer_capacity(&buffer)) {
        (Ok(p), Ok(c)) if !p.is_null() && (p as usize) % std::mem::align_of::<f32>() == 0 => (p, c),
        _ => return -1,
    };
    // SAFETY: the buffer is a live, aligned direct buffer of `cap` bytes; the Kotlin caller does not touch it during
    // this call. The handle came from nativeOpen and is not closed while a read runs (single-threaded caller).
    let out = unsafe { std::slice::from_raw_parts_mut(ptr as *mut f32, cap / 4) };
    let dec = unsafe { &mut *(handle as *mut Decoder) };
    catch_unwind(AssertUnwindSafe(|| match dec.read(out) {
        Ok(n) => n as jint,
        Err(e) => {
            dec.last_error = Some(e.to_string());
            -1
        }
    }))
    .unwrap_or_else(|_| {
        dec.last_error = Some("panic in decoder".into());
        -1
    })
}

/// Text of the last nativeRead error on this handle (for the app's log), or null.
#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_RustAudio_nativeLastError(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return std::ptr::null_mut();
    }
    // SAFETY: as in nativeRead; the handle is live until nativeClose.
    let dec = unsafe { &*(handle as *const Decoder) };
    match dec.last_error.as_deref().map(|m| env.new_string(m)) {
        Some(Ok(s)) => s.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_stopthinkingman_kirok_network_stt_ondevice_RustAudio_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: handle came from nativeOpen and is closed exactly once by the Kotlin wrapper.
        let _ = catch_unwind(AssertUnwindSafe(|| drop(unsafe { Box::from_raw(handle as *mut Decoder) })));
    }
}
