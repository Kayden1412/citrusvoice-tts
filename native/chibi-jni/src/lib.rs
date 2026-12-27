//! Minimal JNI bridge for chibi-tts + chibi-yomi (Japanese on-device TTS).
//!
//! Built in GitHub Actions for `aarch64-linux-android` (Rust 1.95.0) as
//! `libchibi.so`. Only pure-Rust crate APIs are used; wasm-bindgen/web modules
//! are gated out on non-wasm32 targets. Java serializes all calls on one
//! `ChibiEngine` instance, and every JNI function catches Rust panics so an
//! unwind never crosses the FFI boundary.
#![allow(unsafe_op_in_unsafe_fn)]

use std::cell::RefCell;
use std::collections::HashMap;
use std::ffi::{c_char, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};

use chibi_core::gguf::read as read_gguf;
use chibi_tts::model::{Model as TtsModel, Options};
use chibi_yomi::layer1::layer1 as compute_layer1;
use chibi_yomi::model::Model as YomiModel;
use chibi_yomi::words::Words;

type JniEnv = *mut c_void;
type JObject = *mut c_void;
type JByteArray = *mut c_void;
type JString = *mut c_void;
type JObjectArray = *mut c_void;
type JFloatArray = *mut c_void;

// Indices into Android's JNINativeInterface_ table (platform jni.h has four
// void* reserved slots before GetVersion, which NDK's jni.h omits).
const IDX_FIND_CLASS: usize = 6;
const IDX_THROW_NEW: usize = 14;
const IDX_DELETE_LOCAL_REF: usize = 23;
const IDX_GET_STRING_LENGTH: usize = 164;
const IDX_GET_STRING_CHARS: usize = 165;
const IDX_RELEASE_STRING_CHARS: usize = 166;
const IDX_NEW_STRING_UTF: usize = 167;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_NEW_OBJECT_ARRAY: usize = 172;
const IDX_SET_OBJECT_ARRAY_ELEMENT: usize = 174;
const IDX_NEW_FLOAT_ARRAY: usize = 181;
const IDX_GET_BYTE_ARRAY_REGION: usize = 200;
const IDX_SET_FLOAT_ARRAY_REGION: usize = 213;
const IDX_EXCEPTION_CHECK: usize = 228;

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn set_error(message: &str) {
    LAST_ERROR.with(|e| *e.borrow_mut() = message.to_owned());
}

/// Reads the functions table pointer of `JNIEnv` and returns the entry at `idx`
/// as the requested `extern "C"` function type.
unsafe fn vtable_fn<F>(env: JniEnv, idx: usize) -> F {
    let table = *(env as *const *const usize);
    std::mem::transmute_copy(&*table.add(idx))
}

unsafe fn jni_string(env: JniEnv, value: JString) -> Result<String, String> {
    if value.is_null() {
        return Err("null Java string".into());
    }
    type GetFn = unsafe extern "C" fn(JniEnv, JString, *mut u8) -> *const u16;
    type ReleaseFn = unsafe extern "C" fn(JniEnv, JString, *const u16);
    let get: GetFn = vtable_fn(env, IDX_GET_STRING_CHARS);
    let release: ReleaseFn = vtable_fn(env, IDX_RELEASE_STRING_CHARS);
    let chars = get(env, value, std::ptr::null_mut());
    if chars.is_null() {
        return Err("GetStringChars failed".into());
    }
    let len: i32 = vtable_fn::<unsafe extern "C" fn(JniEnv, JString) -> i32>(
        env, IDX_GET_STRING_LENGTH
    )(env, value);
    let units = std::slice::from_raw_parts(chars, len.max(0) as usize);
    let out = String::from_utf16(units).map_err(|e| format!("invalid UTF-16 from Java: {e}"))?;
    release(env, value, chars);
    Ok(out)
}

unsafe fn jni_bytes(env: JniEnv, array: JByteArray) -> Result<Vec<u8>, String> {
    if array.is_null() {
        return Err("null Java byte array".into());
    }
    type LenFn = unsafe extern "C" fn(JniEnv, JObject) -> i32;
    type RegionFn = unsafe extern "C" fn(JniEnv, JByteArray, i32, i32, *mut u8);
    let len: LenFn = vtable_fn(env, IDX_GET_ARRAY_LENGTH);
    let region: RegionFn = vtable_fn(env, IDX_GET_BYTE_ARRAY_REGION);
    let n = len(env, array);
    if n < 0 {
        return Err("negative Java byte array length".into());
    }
    let mut out = vec![0u8; n as usize];
    if n > 0 {
        region(env, array, 0, n, out.as_mut_ptr());
        let check: unsafe extern "C" fn(JniEnv) -> u8 = vtable_fn(env, IDX_EXCEPTION_CHECK);
        if check(env) != 0 {
            return Err("GetByteArrayRegion threw".into());
        }
    }
    Ok(out)
}

unsafe fn throw_runtime(env: JniEnv, message: &str) {
    set_error(message);
    type FindFn = unsafe extern "C" fn(JniEnv, *const c_char) -> JObject;
    type ThrowFn = unsafe extern "C" fn(JniEnv, JObject, *const c_char) -> i32;
    type DeleteFn = unsafe extern "C" fn(JniEnv, JObject);
    let find: FindFn = vtable_fn(env, IDX_FIND_CLASS);
    let throw: ThrowFn = vtable_fn(env, IDX_THROW_NEW);
    let delete: DeleteFn = vtable_fn(env, IDX_DELETE_LOCAL_REF);
    let class = find(env, c"java/lang/RuntimeException".as_ptr());
    if !class.is_null() {
        let msg = std::ffi::CString::new(message.replace('\0', " ")).unwrap_or_default();
        throw(env, class, msg.as_ptr());
        delete(env, class);
    }
}

unsafe fn new_java_string(env: JniEnv, value: &str) -> JString {
    type NewFn = unsafe extern "C" fn(JniEnv, *const c_char) -> JString;
    let new: NewFn = vtable_fn(env, IDX_NEW_STRING_UTF);
    let text = std::ffi::CString::new(value.replace('\0', " ")).unwrap_or_default();
    new(env, text.as_ptr())
}

/// Backing GGUF bytes stay at a stable heap address for the lifetime of the
/// handle and are never mutated; the model fields are declared before the
/// byte buffers so Rust drops the models first.
struct Handle {
    // Drop order: models first, then the byte slices they borrow.
    tts: TtsModel<'static>,
    yomi: YomiModel<'static>,
    words: Words,
    voice_names: Vec<String>,
    symbols: HashMap<String, usize>,
    sample_rate: f32,
    max_tokens: usize,
    #[allow(dead_code)]
    tts_bytes: Vec<u8>,
    #[allow(dead_code)]
    yomi_bytes: Vec<u8>,
}

impl Handle {
    fn new(tts_bytes: Vec<u8>, yomi_bytes: Vec<u8>, words_tsv: &str) -> Result<Self, String> {
        // SAFETY: the Vec heap buffers are never resized or mutated after this
        // point, and the fields of Handle are dropped in declaration order so
        // both models are dropped before their backing Vec<u8>.
        let tts_slice: &'static [u8] =
            unsafe { std::slice::from_raw_parts(tts_bytes.as_ptr(), tts_bytes.len()) };
        let yomi_slice: &'static [u8] =
            unsafe { std::slice::from_raw_parts(yomi_bytes.as_ptr(), yomi_bytes.len()) };
        let tts_file = read_gguf(tts_slice)?;
        let tts = TtsModel::new(&tts_file)?;
        let yomi_file = read_gguf(yomi_slice)?;
        let yomi = YomiModel::new(&yomi_file)?;
        let words = Words::parse(&words_tsv.replace('\r', ""))?;
        let voice_names = tts.config.voices.clone();
        let symbols = tts
            .config
            .symbols
            .iter()
            .enumerate()
            .map(|(i, s)| (s.clone(), i))
            .collect();
        let sample_rate = tts.config.sample_rate;
        let max_tokens = tts.config.max_tokens;
        Ok(Handle {
            tts,
            yomi,
            words,
            voice_names,
            symbols,
            sample_rate,
            max_tokens,
            tts_bytes,
            yomi_bytes,
        })
    }
}

const ENDS: &str = "。．！？!?…";
const OPENING: &str = "「『（(【〈《“‘";
const CLOSING: &str = "」』）)】〉》\"'”’";
const PEAK_LIMIT: f32 = 0.99;

fn is_space(c: char) -> bool {
    c.is_whitespace() || c == '\u{feff}'
}

fn has_word(c: char) -> bool {
    c.is_alphanumeric()
}

/// A port of js/frontend.js `finished`: add 。 when the sentence has no final mark.
fn finished(text: &str) -> String {
    let body = text.trim_end_matches(is_space);
    if body.is_empty() {
        return text.to_owned();
    }
    let mut end = body.len();
    while end > 0 {
        let last = body[..end].chars().next_back().unwrap();
        if CLOSING.contains(last) {
            end -= last.len_utf8();
        } else {
            break;
        }
    }
    let last = body[..end].chars().next_back();
    if let Some(c) = last {
        if (ENDS.to_owned() + "、，,").contains(c) {
            return text.to_owned();
        }
    }
    format!("{body}。")
}

fn decimal_point(chars: &[char], i: usize) -> bool {
    chars[i] == '．'
        && i > 0
        && i + 1 < chars.len()
        && chars[i - 1].is_numeric()
        && chars[i + 1].is_numeric()
}

/// A port of js/frontend.js `sentences`: split on 。！？!?… and line breaks,
/// keeping closing brackets with their sentence and never splitting １．５.
fn sentences(text: &str) -> Vec<String> {
    let mut parts: Vec<String> = Vec::new();
    for line in text.split(['\r', '\n']) {
        let chars: Vec<char> = line.trim_matches(is_space).chars().collect();
        let mut current = String::new();
        let mut depth = 0i32;
        let mut ended = false;
        for (i, &c) in chars.iter().enumerate() {
            if ended && (CLOSING.contains(c) || ENDS.contains(c)) {
                if let Some(last) = parts.last_mut() {
                    last.push(c);
                }
                continue;
            }
            ended = false;
            current.push(c);
            if OPENING.contains(c) {
                depth += 1;
            } else if CLOSING.contains(c) && depth > 0 {
                depth -= 1;
            } else if ENDS.contains(c) && depth == 0 && !decimal_point(&chars, i) {
                parts.push(std::mem::take(&mut current));
                ended = true;
            }
        }
        if !current.trim_matches(is_space).is_empty() {
            parts.push(current);
        }
    }
    let mut merged: Vec<String> = Vec::new();
    for part in parts {
        if !merged.is_empty() && !part.chars().any(has_word) {
            if let Some(last) = merged.last_mut() {
                last.push_str(&part);
            }
        } else {
            merged.push(part);
        }
    }
    merged
        .into_iter()
        .filter(|part| part.chars().any(has_word))
        .map(|part| part.trim_matches(is_space).to_owned())
        .collect()
}

/// A port of js/frontend.js `shorter`: split at commas else in half.
fn shorter(text: &str) -> Vec<String> {
    let pieces: Vec<String> = text
        .split_inclusive(['、', '，', ',', '；', ';', '：', ':'])
        .filter(|part| !part.is_empty())
        .map(|part| part.to_owned())
        .collect();
    if pieces.len() > 1 {
        return pieces;
    }
    let chars: Vec<char> = text.chars().collect();
    if chars.len() < 2 {
        return Vec::new();
    }
    let half = (chars.len() + 1) / 2;
    vec![chars[..half].iter().collect(), chars[half..].iter().collect()]
}

fn limit_peak(audio: &mut [f32]) {
    let loudest = audio.iter().map(|v| v.abs()).fold(0.0f32, f32::max);
    if loudest > PEAK_LIMIT {
        let scale = PEAK_LIMIT / loudest;
        for v in audio.iter_mut() {
            *v *= scale;
        }
    }
}

fn synthesize_one(
    handle: &Handle,
    ids: &[usize],
    stress: &[usize],
    voice: usize,
    speed: f32,
    pitch_shift: f32,
    pitch_range: f32,
    seed: u32,
) -> Result<Vec<f32>, String> {
    let options = Options {
        voice,
        speed,
        pitch_shift,
        pitch_range,
        seed,
    };
    let out = handle
        .tts
        .synthesize(ids, stress, &options, None, None, |d| Ok::<_, String>(d))?;
    Ok(out.audio)
}

fn synthesize_sentence(
    handle: &Handle,
    sentence: &str,
    voice: usize,
    speed: f32,
    pitch_shift: f32,
    pitch_range: f32,
    seed: u32,
    depth: usize,
) -> Result<Vec<f32>, String> {
    let (text, spans) = handle.words.find(sentence, &Words::default());
    let output = match handle.yomi.read(&text, &spans) {
        Ok(out) => out,
        Err(_) if depth < 8 => return synthesize_pieces(handle, sentence, voice, speed, pitch_shift, pitch_range, seed, depth + 1),
        Err(e) => return Err(e),
    };
    let layer = match compute_layer1(&text, &output.tokens, &output.long) {
        Ok(l) => l,
        Err(_) if depth < 8 => return synthesize_pieces(handle, sentence, voice, speed, pitch_shift, pitch_range, seed, depth + 1),
        Err(e) => return Err(e),
    };
    if layer.symbols.len() != layer.pitch.len() || layer.symbols.is_empty() {
        return Err("chibi-yomi returned mismatched layer 1 symbols and pitch".into());
    }
    let unknown = handle.symbols.get("<unk>").copied().unwrap_or(0);
    let ids: Vec<usize> = layer
        .symbols
        .iter()
        .map(|s| handle.symbols.get(s).copied().unwrap_or(unknown))
        .collect();
    let stress: Vec<usize> = layer.pitch.iter().map(|&p| p as usize).collect();
    if ids.len() > handle.max_tokens.saturating_sub(12) {
        if depth < 8 {
            return synthesize_pieces(handle, sentence, voice, speed, pitch_shift, pitch_range, seed, depth + 1);
        }
        return Err(format!("sentence is too long for chibi-tts ({} tokens)", ids.len()));
    }
    synthesize_one(handle, &ids, &stress, voice, speed, pitch_shift, pitch_range, seed)
}

fn synthesize_pieces(
    handle: &Handle,
    text: &str,
    voice: usize,
    speed: f32,
    pitch_shift: f32,
    pitch_range: f32,
    seed: u32,
    depth: usize,
) -> Result<Vec<f32>, String> {
    let parts = shorter(text);
    if parts.is_empty() {
        return Err(format!("too long to speak, and too short to split: {text}"));
    }
    let mut audio = Vec::new();
    for part in parts {
        let chunk = synthesize_sentence(
            handle, &part, voice, speed, pitch_shift, pitch_range, seed, depth,
        )?;
        audio.extend_from_slice(&chunk);
    }
    Ok(audio)
}

fn synthesize_text(
    handle: &Handle,
    text: &str,
    voice: usize,
    speed: f32,
    pitch_shift: f32,
    pitch_range: f32,
    seed: u32,
) -> Result<Vec<f32>, String> {
    if voice >= handle.voice_names.len() {
        return Err(format!("no voice {voice}; the voices are {}", handle.voice_names.join(", ")));
    }
    if !(0.25..=4.0).contains(&speed) || !pitch_shift.is_finite() || !(0.0..=3.0).contains(&pitch_range) {
        return Err("speed, pitch_shift or pitch_range out of range".into());
    }
    let mut audio = Vec::new();
    for sentence in sentences(&finished(text)) {
        let chunk = synthesize_sentence(
            handle, &sentence, voice, speed, pitch_shift, pitch_range, seed, 0,
        )?;
        audio.extend_from_slice(&chunk);
    }
    if audio.is_empty() {
        return Err("chibi-tts reads Japanese sentences only".into());
    }
    limit_peak(&mut audio);
    Ok(audio)
}

unsafe fn handle_of(ptr: i64) -> Result<&'static Handle, String> {
    // Android arm64 uses top-byte-ignored tagged heap pointers (0xb4...),
    // which are negative when interpreted as a signed jlong. Only 0 is invalid.
    if ptr == 0 {
        return Err("invalid chibi handle".into());
    }
    Ok(&*(ptr as *const Handle))
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeCreate(
    env: JniEnv,
    _class: JObject,
    tts_gguf: JByteArray,
    yomi_gguf: JByteArray,
    words_tsv: JString,
) -> i64 {
    match catch_unwind(AssertUnwindSafe(|| {
        let tts = unsafe { jni_bytes(env, tts_gguf)? };
        let yomi = unsafe { jni_bytes(env, yomi_gguf)? };
        let words = unsafe { jni_string(env, words_tsv)? };
        let handle = Box::new(Handle::new(tts, yomi, &words)?);
        Ok::<i64, String>(Box::into_raw(handle) as i64)
    })) {
        Ok(Ok(ptr)) => {
            set_error("");
            ptr
        }
        Ok(Err(e)) => {
            unsafe { throw_runtime(env, &e) };
            0
        }
        Err(_) => {
            unsafe { throw_runtime(env, "Rust panic while creating chibi engine") };
            0
        }
    }
}

/// Variant taking app-private file paths, so large GGUF files never need to be
/// copied into the Java heap.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeCreateFromPaths(
    env: JniEnv,
    _class: JObject,
    tts_path: JString,
    yomi_path: JString,
    words_path: JString,
) -> i64 {
    match catch_unwind(AssertUnwindSafe(|| {
        let tts = unsafe { jni_string(env, tts_path)? };
        let yomi = unsafe { jni_string(env, yomi_path)? };
        let words_path = unsafe { jni_string(env, words_path)? };
        let tts_bytes = std::fs::read(&tts).map_err(|e| format!("cannot read {tts}: {e}"))?;
        let yomi_bytes = std::fs::read(&yomi).map_err(|e| format!("cannot read {yomi}: {e}"))?;
        let words = std::fs::read_to_string(&words_path)
            .map_err(|e| format!("cannot read {words_path}: {e}"))?;
        let handle = Box::new(Handle::new(tts_bytes, yomi_bytes, &words)?);
        Ok::<i64, String>(Box::into_raw(handle) as i64)
    })) {
        Ok(Ok(ptr)) => {
            set_error("");
            ptr
        }
        Ok(Err(e)) => {
            unsafe { throw_runtime(env, &e) };
            0
        }
        Err(_) => {
            unsafe { throw_runtime(env, "Rust panic while creating chibi engine") };
            0
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeDestroy(
    env: JniEnv,
    _class: JObject,
    handle: i64,
) {
    if catch_unwind(AssertUnwindSafe(|| {
        if handle != 0 {
            drop(unsafe { Box::from_raw(handle as *mut Handle) });
        }
        set_error("");
    }))
    .is_err()
    {
        unsafe { throw_runtime(env, "Rust panic while destroying chibi engine") };
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeVoiceNames(
    env: JniEnv,
    _class: JObject,
    handle: i64,
) -> JObjectArray {
    match catch_unwind(AssertUnwindSafe(|| -> Result<JObjectArray, String> {
        let h = unsafe { handle_of(handle)? };
        type NewArrayFn = unsafe extern "C" fn(JniEnv, i32, JObject, JObject) -> JObjectArray;
        type SetElemFn = unsafe extern "C" fn(JniEnv, JObjectArray, i32, JObject);
        type FindFn = unsafe extern "C" fn(JniEnv, *const c_char) -> JObject;
        type DeleteFn = unsafe extern "C" fn(JniEnv, JObject);
        let new_array: NewArrayFn = vtable_fn(env, IDX_NEW_OBJECT_ARRAY);
        let set_elem: SetElemFn = vtable_fn(env, IDX_SET_OBJECT_ARRAY_ELEMENT);
        let find: FindFn = vtable_fn(env, IDX_FIND_CLASS);
        let delete: DeleteFn = vtable_fn(env, IDX_DELETE_LOCAL_REF);
        let string_class = find(env, c"java/lang/String".as_ptr());
        if string_class.is_null() {
            return Err("java/lang/String class not found".into());
        }
        let array = new_array(env, h.voice_names.len() as i32, string_class, std::ptr::null_mut());
        delete(env, string_class);
        if array.is_null() {
            return Err("NewObjectArray failed".into());
        }
        for (i, name) in h.voice_names.iter().enumerate() {
            let value = unsafe { new_java_string(env, name) };
            set_elem(env, array, i as i32, value);
            delete(env, value);
        }
        Ok(array)
    })) {
        Ok(Ok(array)) => array,
        Ok(Err(e)) => {
            unsafe { throw_runtime(env, &e) };
            std::ptr::null_mut()
        }
        Err(_) => {
            unsafe { throw_runtime(env, "Rust panic while reading chibi voices") };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeSampleRate(
    env: JniEnv,
    _class: JObject,
    handle: i64,
) -> f32 {
    match catch_unwind(AssertUnwindSafe(|| -> Result<f32, String> {
        Ok(unsafe { handle_of(handle)? }.sample_rate)
    })) {
        Ok(Ok(rate)) => rate,
        Ok(Err(e)) => {
            unsafe { throw_runtime(env, &e) };
            0.0
        }
        Err(_) => {
            unsafe { throw_runtime(env, "Rust panic while reading chibi sample rate") };
            0.0
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeSynthesize(
    env: JniEnv,
    _class: JObject,
    handle: i64,
    nfkc_text: JString,
    voice_index: i32,
    speed: f32,
    pitch_shift: f32,
    pitch_range: f32,
    seed: i32,
) -> JFloatArray {
    match catch_unwind(AssertUnwindSafe(|| -> Result<JFloatArray, String> {
        let h = unsafe { handle_of(handle)? };
        let text = unsafe { jni_string(env, nfkc_text)? };
        let audio = synthesize_text(
            h, &text, voice_index as usize, speed, pitch_shift, pitch_range, seed as u32,
        )?;
        type NewArrayFn = unsafe extern "C" fn(JniEnv, i32) -> JFloatArray;
        type SetRegionFn = unsafe extern "C" fn(JniEnv, JFloatArray, i32, i32, *const f32);
        let new_array: NewArrayFn = vtable_fn(env, IDX_NEW_FLOAT_ARRAY);
        let set_region: SetRegionFn = vtable_fn(env, IDX_SET_FLOAT_ARRAY_REGION);
        let out = new_array(env, audio.len() as i32);
        if out.is_null() {
            return Err("NewFloatArray failed".into());
        }
        if !audio.is_empty() {
            set_region(env, out, 0, audio.len() as i32, audio.as_ptr());
            let check: unsafe extern "C" fn(JniEnv) -> u8 = vtable_fn(env, IDX_EXCEPTION_CHECK);
            if check(env) != 0 {
                return Err("SetFloatArrayRegion threw".into());
            }
        }
        Ok(out)
    })) {
        Ok(Ok(array)) => {
            set_error("");
            array
        }
        Ok(Err(e)) => {
            unsafe { throw_runtime(env, &e) };
            std::ptr::null_mut()
        }
        Err(_) => {
            unsafe { throw_runtime(env, "Rust panic during chibi synthesis") };
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_citrusvoice_tts_ChibiEngine_nativeLastError(
    env: JniEnv,
    _class: JObject,
) -> JString {
    match catch_unwind(AssertUnwindSafe(|| {
        let message = LAST_ERROR.with(|e| e.borrow().clone());
        unsafe { new_java_string(env, &message) }
    })) {
        Ok(s) => s,
        Err(_) => std::ptr::null_mut(),
    }
}
