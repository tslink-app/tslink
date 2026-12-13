//! tslink core: WebTransport server for the car page, called from the
//! Android engine over JNI (class app.tslink.engine.NativeCore).

pub mod cert;
pub mod pair;
pub mod rate;
pub mod server;

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{Global, JByteBuffer, JClass, JObject, JString};
use jni::signature::MethodSignature;
use jni::strings::{JNIStr, JNIString};
use jni::sys::{jboolean, jint, jlong};
use jni::{EnvUnowned, JValue, JavaVM, jni_sig, jni_str};
use std::sync::{Arc, Once};

struct JniListener {
    vm: JavaVM,
    obj: Global<JObject<'static>>,
}

enum Arg {
    Str(String),
    Int(i32),
    Bool(bool),
}

impl JniListener {
    /// Call a void Java method from a native thread. The attachment runs the
    /// call in its own local frame and clears any Java exception it throws.
    fn call(&self, name: &JNIStr, sig: MethodSignature<'_, '_>, args: &[Arg]) {
        let r = self.vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let mut strings = Vec::new();
            for a in args {
                if let Arg::Str(s) = a {
                    strings.push(env.new_string(s)?);
                }
            }
            let mut strings = strings.iter();
            let vals: Vec<JValue> = args
                .iter()
                .map(|a| match a {
                    Arg::Str(_) => JValue::Object(strings.next().expect("one string per Str")),
                    Arg::Int(i) => JValue::Int(*i),
                    Arg::Bool(b) => JValue::Bool(*b),
                })
                .collect();
            env.call_method(&self.obj, name, &sig, &vals)?;
            Ok(())
        });
        if let Err(e) = r {
            log::warn!("{name:?} failed: {e}");
        }
    }
}

impl server::Listener for JniListener {
    fn on_session(&self, connected: bool, remote: &str) {
        self.call(jni_str!("onSession"), jni_sig!("(ZLjava/lang/String;)V"), &[Arg::Bool(connected), Arg::Str(remote.into())]);
    }

    fn on_control(&self, json: &str) {
        self.call(jni_str!("onControl"), jni_sig!("(Ljava/lang/String;)V"), &[Arg::Str(json.into())]);
    }

    fn on_keyframe_needed(&self, pane: u16) {
        self.call(jni_str!("onKeyframeNeeded"), jni_sig!("(I)V"), &[Arg::Int(pane as i32)]);
    }

    fn on_rate(&self, level: u32) {
        self.call(jni_str!("onRate"), jni_sig!("(I)V"), &[Arg::Int(level as i32)]);
    }

    fn on_paired(&self, remote: &str) {
        self.call(jni_str!("onPaired"), jni_sig!("(Ljava/lang/String;)V"), &[Arg::Str(remote.into())]);
    }
}

fn init_logging() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        #[cfg(target_os = "android")]
        android_logger::init_once(android_logger::Config::default().with_max_level(log::LevelFilter::Info).with_tag("tslink-core"));
    });
}

/// The Kotlin side guarantees no call uses a handle after nativeStop
/// (Engine keeps it in an AtomicLong and zeroes it first).
fn handle_ref(h: jlong) -> Option<&'static server::Server> {
    if h == 0 { None } else { Some(unsafe { &*(h as *const server::Server) }) }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativeStart<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    port: jint,
    code: JString<'a>,
    allow: JString<'a>,
    listener: JObject<'a>,
) -> jlong {
    init_logging();
    env.with_env(|env| -> jni::errors::Result<jlong> {
        let (code, allow) = (code.try_to_string(env)?, allow.try_to_string(env)?);
        let (vm, obj) = (env.get_java_vm()?, env.new_global_ref(listener)?);
        let opts = server::Options { port: port as u16, code, allow };
        match server::Server::start(opts, Arc::new(JniListener { vm, obj })) {
            Ok(s) => Ok(Box::into_raw(Box::new(s)) as jlong),
            Err(e) => {
                log::error!("start failed: {e:#}");
                env.throw_new(jni_str!("java/io/IOException"), JNIString::from(format!("{e:#}")))?;
                Ok(0)
            }
        }
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Send one encoded access unit from a direct ByteBuffer (MediaCodec output).
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativeSendFrame<'a>(
    mut env: EnvUnowned<'a>,
    _class: JClass<'a>,
    handle: jlong,
    pane: jint,
    buffer: JByteBuffer<'a>,
    offset: jint,
    size: jint,
    pts_us: jlong,
    flags: jint,
) -> jboolean {
    let Some(server) = handle_ref(handle) else { return false };
    let (Ok(offset), Ok(size), Ok(pane)) = (usize::try_from(offset), usize::try_from(size), u16::try_from(pane)) else {
        return false;
    };
    env.with_env_no_catch(|env| -> jni::errors::Result<bool> {
        let (Ok(ptr), Ok(cap)) = (env.get_direct_buffer_address(&buffer), env.get_direct_buffer_capacity(&buffer)) else {
            return Ok(false);
        };
        if ptr.is_null() || offset.checked_add(size).is_none_or(|end| end > cap) {
            return Ok(false);
        }
        let data = unsafe { std::slice::from_raw_parts(ptr.add(offset), size) };
        Ok(server.send_frame(pane, flags as u8, pts_us as u64, data))
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativeSendControl<'a>(mut env: EnvUnowned<'a>, _class: JClass<'a>, handle: jlong, json: JString<'a>) {
    let Some(server) = handle_ref(handle) else { return };
    env.with_env(|env| -> jni::errors::Result<()> {
        server.send_control(&json.try_to_string(env)?);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativeStop<'a>(_env: EnvUnowned<'a>, _class: JClass<'a>, handle: jlong) {
    if handle != 0 {
        let server = unsafe { Box::from_raw(handle as *mut server::Server) };
        server.shutdown();
    }
}

/// The phone scanned a car page's QR code: hand that page the pairing code,
/// sealed with the secret (server::Server::pair).
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativePair<'a>(mut env: EnvUnowned<'a>, _class: JClass<'a>, handle: jlong, secret: JString<'a>, code: JString<'a>) {
    let Some(server) = handle_ref(handle) else { return };
    env.with_env(|env| -> jni::errors::Result<()> {
        server.pair(&secret.try_to_string(env)?, &code.try_to_string(env)?);
        Ok(())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}

/// Hex SHA-256 of this week's certificate for a pairing code (diagnostics).
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_tslink_engine_NativeCore_nativeCertHash<'a>(mut env: EnvUnowned<'a>, _class: JClass<'a>, code: JString<'a>) -> JString<'a> {
    env.with_env(|env| -> jni::errors::Result<JString<'a>> {
        let code = code.try_to_string(env)?;
        env.new_string(cert::make(&code, cert::now_unix()).hash_hex())
    })
    .resolve::<ThrowRuntimeExAndDefault>()
}
