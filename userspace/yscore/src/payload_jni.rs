#![allow(non_snake_case)]

use std::cell::RefCell;
use std::io;
use std::path::Path;
use std::ptr;
use std::slice;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{JNI_FALSE, jboolean, jint, jlong, jobject, jstring};
use ksu_core::boot_kmi;
use ksu_core::payload::{self, ProbeResult, RangeReader};

use crate::{jni_guard, jni_guard_void};

const RANGE_SOURCE_CLASS: &str = "com/vorthas/yusu/core/tasks/RangeSource";
const LINE_CALLBACK_CLASS: &str = "com/vorthas/yusu/core/tasks/LineCallback";
const NATIVE_PROBE_RESULT_CLASS: &str = "com/vorthas/yusu/core/tasks/NativeProbeResult";
const IO_EXCEPTION_CLASS: &str = "java/io/IOException";

const LOCAL_FRAME_CAPACITY: i32 = 16;

struct JniRangeReader<'a, 'local> {
    env: &'a RefCell<JNIEnv<'local>>,
    source: &'a JObject<'local>,
    read_range_mid: JMethodID,
    len: u64,
}

impl<'a, 'local> JniRangeReader<'a, 'local> {
    fn new(env_cell: &'a RefCell<JNIEnv<'local>>, source: &'a JObject<'local>) -> io::Result<Self> {
        if source.is_null() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "RangeSource is null",
            ));
        }

        let (read_range_mid, len) = {
            let mut env = env_cell.borrow_mut();
            env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                let cls = env.find_class(RANGE_SOURCE_CLASS)?;
                let size_mid = env.get_method_id(&cls, "size", "()J")?;
                let read_range_mid = env.get_method_id(&cls, "readRange", "(JI)[B")?;

                // SAFETY: `source` is a non-null `RangeSource` and `size_mid` matches `()J`.
                let size_val = unsafe {
                    env.call_method_unchecked(
                        source,
                        size_mid,
                        ReturnType::Primitive(Primitive::Long),
                        &[],
                    )
                }?;
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let size_jlong = size_val.j()?;
                Ok((read_range_mid, size_jlong))
            })
            .map_err(|err| io::Error::other(format!("RangeSource init failed: {err}")))?
        };

        let len = u64::try_from(len).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "RangeSource.size() returned negative length",
            )
        })?;

        Ok(Self {
            env: env_cell,
            source,
            read_range_mid,
            len,
        })
    }
}

impl RangeReader for JniRangeReader<'_, '_> {
    fn len(&self) -> u64 {
        self.len
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        if buf.is_empty() {
            return Ok(());
        }
        let end = offset
            .checked_add(buf.len() as u64)
            .ok_or_else(|| io::Error::new(io::ErrorKind::UnexpectedEof, "range offset overflow"))?;
        if end > self.len {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "read past end of RangeSource",
            ));
        }

        let mut done = 0usize;
        while done < buf.len() {
            let cur_offset = offset + done as u64;
            let cur_offset_jlong = jlong::try_from(cur_offset).map_err(|_| {
                io::Error::new(io::ErrorKind::InvalidInput, "range offset exceeds jlong")
            })?;
            let remaining = buf.len() - done;
            let want = jint::try_from(remaining).unwrap_or(jint::MAX);

            let chunk_res: io::Result<usize> = {
                let mut env = self.env.borrow_mut();
                let frame_res = env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                    if env.exception_check()? {
                        return Err(jni::errors::Error::JavaException);
                    }
                    let args = [
                        JValue::Long(cur_offset_jlong).as_jni(),
                        JValue::Int(want).as_jni(),
                    ];
                    // SAFETY: `self.source` is a valid `RangeSource` and `read_range_mid` matches `(JI)[B`.
                    let ret = unsafe {
                        env.call_method_unchecked(
                            self.source,
                            self.read_range_mid,
                            ReturnType::Array,
                            &args,
                        )
                    }?;
                    if env.exception_check()? {
                        return Err(jni::errors::Error::JavaException);
                    }

                    let obj = ret.l()?;
                    if obj.is_null() {
                        return Ok(Err(io::Error::new(
                            io::ErrorKind::UnexpectedEof,
                            "RangeSource.readRange returned null",
                        )));
                    }

                    let arr = JByteArray::from(obj);
                    let arr_len_raw = env.get_array_length(&arr)?;
                    let Ok(arr_len) = usize::try_from(arr_len_raw) else {
                        return Ok(Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "RangeSource.readRange returned negative array length",
                        )));
                    };
                    if arr_len == 0 {
                        return Ok(Err(io::Error::new(
                            io::ErrorKind::UnexpectedEof,
                            "RangeSource.readRange returned empty array",
                        )));
                    }

                    let copy_len = arr_len.min(remaining);
                    let dst = &mut buf[done..done + copy_len];
                    // SAFETY: `u8` and `i8` have identical layout and all bit patterns are valid.
                    let dst_i8 = unsafe {
                        slice::from_raw_parts_mut(dst.as_mut_ptr().cast::<i8>(), copy_len)
                    };
                    env.get_byte_array_region(&arr, 0, dst_i8)?;
                    if env.exception_check()? {
                        return Err(jni::errors::Error::JavaException);
                    }
                    Ok(Ok(copy_len))
                });

                match frame_res {
                    Ok(inner) => inner,
                    Err(err) => Err(io::Error::other(format!(
                        "RangeSource.readRange failed: {err}"
                    ))),
                }
            };

            done += chunk_res?;
        }

        Ok(())
    }
}

fn resolve_line_callback_mid<'local>(
    env_cell: &RefCell<JNIEnv<'local>>,
    callback: &JObject<'local>,
) -> io::Result<Option<JMethodID>> {
    if callback.is_null() {
        return Ok(None);
    }
    let mut env = env_cell.borrow_mut();
    let mid = env
        .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            let cls = env.find_class(LINE_CALLBACK_CLASS)?;
            env.get_method_id(&cls, "onLine", "(Ljava/lang/String;)V")
        })
        .map_err(|err| io::Error::other(format!("LineCallback lookup failed: {err}")))?;
    Ok(Some(mid))
}

fn emit_line<'local>(
    env_cell: &RefCell<JNIEnv<'local>>,
    callback: &JObject<'local>,
    on_line_mid: JMethodID,
    line: &str,
) {
    let mut env = env_cell.borrow_mut();
    if env.exception_check().unwrap_or(true) {
        return;
    }
    let res: jni::errors::Result<()> = env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
        let jline = env.new_string(line)?;
        let args = [JValue::Object(&jline).as_jni()];
        // SAFETY: `callback` is a non-null `LineCallback` and `on_line_mid` matches `(Ljava/lang/String;)V`.
        unsafe {
            env.call_method_unchecked(
                callback,
                on_line_mid,
                ReturnType::Primitive(Primitive::Void),
                &args,
            )
        }?;
        Ok(())
    });
    if let Err(err) = res {
        log::warn!("LineCallback.onLine failed: {err}");
    }
}

fn throw_io_exception(env: &mut JNIEnv<'_>, msg: &str) {
    match env.exception_check() {
        Ok(true) => return,
        Ok(false) => {}
        Err(err) => {
            log::error!("exception_check failed before throwing IOException: {err}");
            return;
        }
    }
    if let Err(err) = env.throw_new(IO_EXCEPTION_CLASS, msg) {
        log::error!("failed to throw IOException ({msg}): {err}");
    }
}

fn build_probe_result<'local>(
    env: &mut JNIEnv<'local>,
    result: &ProbeResult,
) -> jni::errors::Result<jobject> {
    let string_cls = env.find_class("java/lang/String")?;
    let partitions_len = jint::try_from(result.partitions.len()).unwrap_or(jint::MAX);
    let partitions_arr = env.new_object_array(partitions_len, &string_cls, JObject::null())?;
    for (idx, part) in result.partitions.iter().enumerate() {
        let Ok(i) = jint::try_from(idx) else {
            break;
        };
        let jpart = env.new_string(part)?;
        env.set_object_array_element(&partitions_arr, i, &jpart)?;
    }

    let kmi_obj: JObject<'local> = match &result.kmi {
        Some(kmi) => env.new_string(kmi)?.into(),
        None => JObject::null(),
    };

    let result_cls = env.find_class(NATIVE_PROBE_RESULT_CLASS)?;
    let obj = env.new_object(
        &result_cls,
        "([Ljava/lang/String;Ljava/lang/String;)V",
        &[JValue::Object(&partitions_arr), JValue::Object(&kmi_obj)],
    )?;
    Ok(obj.into_raw())
}

#[derive(Clone, Copy)]
enum SourceKind {
    Zip,
    RawPayload,
}

fn run_probe<'local>(
    env: JNIEnv<'local>,
    source: &JObject<'local>,
    with_kmi: jboolean,
    progress: &JObject<'local>,
    kind: SourceKind,
) -> jni::errors::Result<jobject> {
    let env_cell = RefCell::new(env);
    let outcome: io::Result<ProbeResult> = (|| {
        let reader = JniRangeReader::new(&env_cell, source)?;
        let on_line_mid = resolve_line_callback_mid(&env_cell, progress)?;
        let want_kmi = with_kmi != JNI_FALSE;
        let mut cb = |line: &str| {
            if let Some(mid) = on_line_mid {
                emit_line(&env_cell, progress, mid, line);
            }
        };
        let cb_opt: Option<&mut dyn FnMut(&str)> =
            on_line_mid.map(|_| &mut cb as &mut dyn FnMut(&str));
        match kind {
            SourceKind::Zip => payload::probe_zip(&reader, want_kmi, cb_opt),
            SourceKind::RawPayload => payload::probe_payload(&reader, want_kmi, cb_opt),
        }
    })();

    let mut env = env_cell.into_inner();
    match outcome {
        Ok(result) => build_probe_result(&mut env, &result),
        Err(err) => {
            throw_io_exception(&mut env, &err.to_string());
            Ok(ptr::null_mut())
        }
    }
}

fn read_required_string(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
    label: &str,
) -> Result<String, String> {
    if value.is_null() {
        return Err(format!("{label} is null"));
    }
    let s: String = env
        .get_string(value)
        .map(Into::into)
        .map_err(|err| format!("failed to read {label}: {err}"))?;
    if s.is_empty() {
        return Err(format!("{label} is empty"));
    }
    Ok(s)
}

fn run_extract<'local>(
    mut env: JNIEnv<'local>,
    source: &JObject<'local>,
    target: &JString<'local>,
    out_path: &JString<'local>,
    console: &JObject<'local>,
    kind: SourceKind,
) {
    let target_str = match read_required_string(&mut env, target, "target partition") {
        Ok(s) => s,
        Err(msg) => {
            throw_io_exception(&mut env, &msg);
            return;
        }
    };
    let out_path_str = match read_required_string(&mut env, out_path, "output path") {
        Ok(s) => s,
        Err(msg) => {
            throw_io_exception(&mut env, &msg);
            return;
        }
    };

    let env_cell = RefCell::new(env);
    let outcome: io::Result<()> = (|| {
        let reader = JniRangeReader::new(&env_cell, source)?;
        let on_line_mid = resolve_line_callback_mid(&env_cell, console)?;
        let mut cb = |line: &str| {
            if let Some(mid) = on_line_mid {
                emit_line(&env_cell, console, mid, line);
            }
        };
        let cb_opt: Option<&mut dyn FnMut(&str)> =
            on_line_mid.map(|_| &mut cb as &mut dyn FnMut(&str));
        match kind {
            SourceKind::Zip => {
                payload::extract_from_zip(&reader, &target_str, Path::new(&out_path_str), cb_opt)
            }
            SourceKind::RawPayload => {
                payload::extract_payload(&reader, &target_str, Path::new(&out_path_str), cb_opt)
            }
        }
    })();

    let mut env = env_cell.into_inner();
    if let Err(err) = outcome {
        throw_io_exception(&mut env, &err.to_string());
    }
}

fn opt_string_to_jstring(env: &JNIEnv<'_>, value: Option<String>) -> jni::errors::Result<jstring> {
    match value {
        Some(s) => Ok(env.new_string(s)?.into_raw()),
        None => Ok(ptr::null_mut()),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeProbeZip<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
    withKmi: jboolean,
    progress: JObject<'local>,
) -> jobject {
    jni_guard("nativeProbeZip", ptr::null_mut(), || {
        run_probe(env, &source, withKmi, &progress, SourceKind::Zip)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeProbePayload<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
    withKmi: jboolean,
    progress: JObject<'local>,
) -> jobject {
    jni_guard("nativeProbePayload", ptr::null_mut(), || {
        run_probe(env, &source, withKmi, &progress, SourceKind::RawPayload)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeExtractFromZip<
    'local,
>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
    target: JString<'local>,
    outPath: JString<'local>,
    console: JObject<'local>,
) {
    jni_guard_void("nativeExtractFromZip", || {
        run_extract(env, &source, &target, &outPath, &console, SourceKind::Zip);
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeExtractPayload<
    'local,
>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
    target: JString<'local>,
    outPath: JString<'local>,
    console: JObject<'local>,
) {
    jni_guard_void("nativeExtractPayload", || {
        run_extract(
            env,
            &source,
            &target,
            &outPath,
            &console,
            SourceKind::RawPayload,
        );
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeParseKmiFromBootFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    path: JString<'local>,
) -> jstring {
    jni_guard("nativeParseKmiFromBootFile", ptr::null_mut(), || {
        if path.is_null() {
            return Ok(ptr::null_mut());
        }
        let path_str: String = env.get_string(&path)?.into();
        if path_str.is_empty() {
            return Ok(ptr::null_mut());
        }
        match boot_kmi::parse_kmi_from_boot_file(Path::new(&path_str)) {
            Ok(kmi) => opt_string_to_jstring(&env, kmi),
            Err(err) => {
                log::debug!("nativeParseKmiFromBootFile({path_str}) failed: {err}");
                Ok(ptr::null_mut())
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeParseKmiFromBootSource<
    'local,
>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    source: JObject<'local>,
) -> jstring {
    jni_guard("nativeParseKmiFromBootSource", ptr::null_mut(), || {
        let env_cell = RefCell::new(env);
        let outcome: io::Result<Option<String>> = (|| {
            let reader = JniRangeReader::new(&env_cell, &source)?;
            boot_kmi::parse_kmi_from_reader(&reader)
        })();
        let env = env_cell.into_inner();
        match outcome {
            Ok(kmi) => opt_string_to_jstring(&env, kmi),
            Err(err) => {
                log::debug!("nativeParseKmiFromBootSource failed: {err}");
                Ok(ptr::null_mut())
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeParseKmiFromBootData<
    'local,
>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    data: JByteArray<'local>,
    fromPrefixOffset: jint,
) -> jstring {
    jni_guard("nativeParseKmiFromBootData", ptr::null_mut(), || {
        if data.is_null() {
            return Ok(ptr::null_mut());
        }
        let bytes = env.convert_byte_array(&data)?;
        let offset = usize::try_from(fromPrefixOffset).unwrap_or(0);
        let kmi = boot_kmi::parse_kmi_from_boot_data(&bytes, offset);
        opt_string_to_jstring(&env, kmi)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_core_tasks_NativePayload_nativeScanKmi<'local>(
    env: JNIEnv<'local>,
    _cls: JClass<'local>,
    data: JByteArray<'local>,
) -> jstring {
    jni_guard("nativeScanKmi", ptr::null_mut(), || {
        if data.is_null() {
            return Ok(ptr::null_mut());
        }
        let bytes = env.convert_byte_array(&data)?;
        let kmi = boot_kmi::scan_kmi(&bytes);
        opt_string_to_jstring(&env, kmi)
    })
}
