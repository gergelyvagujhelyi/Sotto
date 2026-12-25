//! Signal's Sparse Post-Quantum Ratchet for Sotto: `ratchet` is what Sotto uses of it, and below is
//! its JNI border, com.sotto.spqr.Spqr. States and keys are secrets; the caller stores the states.

pub mod ratchet;
mod wipe;

use jni::errors::ErrorPolicy;
use jni::objects::{JByteArray, JClass, JObjectArray};
use jni::strings::JNIString;
use jni::sys::{jboolean, jint};
use jni::{jni_str, Env, EnvUnowned};
use ratchet::Failure;

#[global_allocator]
static MEMORY: wipe::Wiping = wipe::Wiping;

enum Problem {
    Jni(jni::errors::Error),
    Ratchet(Failure),
}

impl From<jni::errors::Error> for Problem {
    fn from(e: jni::errors::Error) -> Self {
        Problem::Jni(e)
    }
}

impl From<Failure> for Problem {
    fn from(e: Failure) -> Self {
        Problem::Ratchet(e)
    }
}

/// Everything that goes wrong here, a panic included, is a GeneralSecurityException in Java: a
/// class of the system's, so that shrinking the app can't take it away.
struct ThrowSecurityException;

impl<T: Default> ErrorPolicy<T, Problem> for ThrowSecurityException {
    type Captures<'unowned_env_local: 'native_method, 'native_method> = ();

    fn on_error<'unowned_env_local: 'native_method, 'native_method>(
        env: &mut Env<'unowned_env_local>,
        _: &mut Self::Captures<'unowned_env_local, 'native_method>,
        problem: Problem,
    ) -> jni::errors::Result<T> {
        match problem {
            // Java's own (out of memory, a null array): already on its way.
            Problem::Jni(_) if env.exception_check() => {}
            Problem::Jni(e) => throw(env, &format!("JNI: {e}")),
            Problem::Ratchet(e) => throw(env, &format!("Post-quantum ratchet: {e}")),
        }
        Ok(T::default())
    }

    fn on_panic<'unowned_env_local: 'native_method, 'native_method>(
        env: &mut Env<'unowned_env_local>,
        _: &mut Self::Captures<'unowned_env_local, 'native_method>,
        _: Box<dyn std::any::Any + Send + 'static>,
    ) -> jni::errors::Result<T> {
        // Not the panic's own words: they might show what it was working on.
        throw(env, "Post-quantum ratchet: panic");
        Ok(T::default())
    }
}

fn throw(env: &mut Env, text: &str) {
    // Its result is "an exception is pending", which is the point.
    let _ = env.throw_new(jni_str!("java/security/GeneralSecurityException"), JNIString::from(text));
}

/// `env.with_env`, with panics kept silent: Rust prints a panic's text before anything catches it.
fn at_border<'local, T: Default>(
    env: &mut EnvUnowned<'local>,
    call: impl FnOnce(&mut Env<'local>) -> Result<T, Problem>,
) -> T {
    static SILENT: std::sync::Once = std::sync::Once::new();
    SILENT.call_once(|| std::panic::set_hook(Box::new(|_| {})));
    env.with_env(call).resolve::<ThrowSecurityException>()
}

type ByteArrays<'local> = JObjectArray<'local, JByteArray<'local>>;

/// `[state, others...]` as a `byte[][]`.
fn arrays<'local>(env: &mut Env<'local>, state: &[u8], others: &[&[Vec<u8>]]) -> Result<ByteArrays<'local>, Problem> {
    let first = env.byte_array_from_slice(state)?;
    let out = ByteArrays::new(env, 1 + others.iter().map(|o| o.len()).sum::<usize>(), &first)?;
    for (i, bytes) in others.iter().flat_map(|o| o.iter()).enumerate() {
        let item = env.byte_array_from_slice(bytes)?;
        out.set_element(env, i + 1, &item)?;
    }
    Ok(out)
}

#[no_mangle]
pub extern "system" fn Java_com_sotto_spqr_Spqr_nativeStart<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    initiator: jboolean,
    known: jboolean,
    secret: JByteArray<'local>,
) -> JByteArray<'local> {
    at_border(&mut env, |env| {
        let secret = env.convert_byte_array(&secret)?;
        Ok(env.byte_array_from_slice(&ratchet::start(initiator, known, &secret)?)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_sotto_spqr_Spqr_nativeStatus<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    state: JByteArray<'local>,
) -> jint {
    at_border(&mut env, |env| { Ok(ratchet::status(&env.convert_byte_array(&state)?)? as jint) })
}

/// `[state, pieces..., keys...]`: as many keys as pieces, or none.
#[no_mangle]
pub extern "system" fn Java_com_sotto_spqr_Spqr_nativeSend<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    state: JByteArray<'local>,
    required: jboolean,
    pieces: jint,
) -> ByteArrays<'local> {
    at_border(&mut env, |env| {
        let state = env.convert_byte_array(&state)?;
        let pieces = usize::try_from(pieces).unwrap_or(0);
        // The system's random numbers; without them it panics, which becomes an exception.
        let sent = ratchet::send(state, required, pieces, &mut rand::TryRngCore::unwrap_err(rand::rngs::OsRng))?;
        arrays(env, &sent.state, &[&sent.pieces, &sent.keys])
    })
}

/// `[state, keys...]`: as many keys as pieces, or none.
#[no_mangle]
pub extern "system" fn Java_com_sotto_spqr_Spqr_nativeReceive<'local>(
    mut env: EnvUnowned<'local>,
    _: JClass<'local>,
    state: JByteArray<'local>,
    required: jboolean,
    pieces: ByteArrays<'local>,
) -> ByteArrays<'local> {
    at_border(&mut env, |env| {
        let state = env.convert_byte_array(&state)?;
        let count = pieces.len(env)?;
        if count > ratchet::MAX_PIECES {
            return Err(Failure::Pieces(count).into());
        }
        let mut read = Vec::with_capacity(count);
        for i in 0..count {
            let piece = pieces.get_element(env, i)?;
            read.push(env.convert_byte_array(&piece)?);
        }
        let received = ratchet::receive(state, required, &read)?;
        arrays(env, &received.state, &[&received.keys])
    })
}
