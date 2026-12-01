#![allow(non_snake_case)]

use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Path, PathBuf};
use std::ptr;
use std::rc::Rc;
use std::slice;
use std::sync::atomic::{AtomicBool, Ordering};

use jni::objects::{
    GlobalRef, JBooleanArray, JByteArray, JClass, JLongArray, JMethodID, JObject, JObjectArray,
    JString, JValue,
};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{JNI_FALSE, jboolean, jint, jlong, jlongArray, jobjectArray};
use jni::{JNIEnv, JavaVM};
use ksu_core::archive::{
    self, ArchiveItem, ArchiveSink, ArchiveSourceProvider, COPY_BUFFER_SIZE, CompressFormat,
    CompressResult, CompressSource, DirectFsSink, DirectFsSourceProvider, ExtractResult,
};

use crate::{jni_guard, jni_guard_void};

const NATIVE_ARCHIVE_ITEM_CLASS: &str = "com/vorthas/yusu/data/filemanager/NativeArchiveItem";
const ARCHIVE_IO_BRIDGE_CLASS: &str = "com/vorthas/yusu/data/filemanager/ArchiveIoBridge";
const INT_PROGRESS_CALLBACK_CLASS: &str = "com/vorthas/yusu/data/filemanager/IntProgressCallback";
const INPUT_STREAM_CLASS: &str = "java/io/InputStream";
const OUTPUT_STREAM_CLASS: &str = "java/io/OutputStream";
const IO_EXCEPTION_CLASS: &str = "java/io/IOException";
const UNSUPPORTED_OP_EXCEPTION_CLASS: &str = "java/lang/UnsupportedOperationException";

const FORMAT_ZIP: jint = 0;
const FORMAT_TAR: jint = 1;
const FORMAT_SEVEN_Z: jint = 2;

const LOCAL_FRAME_CAPACITY: i32 = 16;

struct IoBridgeHandle {
    vm: JavaVM,
    bridge: GlobalRef,
    open_read_mid: JMethodID,
    mkdirs_mid: JMethodID,
    open_write_mid: JMethodID,
    delete_file_mid: JMethodID,
    in_read_mid: JMethodID,
    in_close_mid: JMethodID,
    out_write_mid: JMethodID,
    out_flush_mid: JMethodID,
    out_close_mid: JMethodID,
}

impl IoBridgeHandle {
    fn new(env: &mut JNIEnv<'_>, bridge_obj: &JObject<'_>) -> io::Result<Rc<Self>> {
        if bridge_obj.is_null() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "ArchiveIoBridge is null",
            ));
        }

        let vm = env
            .get_java_vm()
            .map_err(|err| io::Error::other(format!("get_java_vm failed: {err}")))?;
        let bridge = env
            .new_global_ref(bridge_obj)
            .map_err(|err| io::Error::other(format!("ArchiveIoBridge global ref failed: {err}")))?;

        let mids = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                let bridge_cls = env.find_class(ARCHIVE_IO_BRIDGE_CLASS)?;
                let open_read_mid = env.get_method_id(
                    &bridge_cls,
                    "openRead",
                    "(Ljava/lang/String;)Ljava/io/InputStream;",
                )?;
                let mkdirs_mid =
                    env.get_method_id(&bridge_cls, "mkdirs", "(Ljava/lang/String;)V")?;
                let open_write_mid = env.get_method_id(
                    &bridge_cls,
                    "openWrite",
                    "(Ljava/lang/String;)Ljava/io/OutputStream;",
                )?;
                let delete_file_mid =
                    env.get_method_id(&bridge_cls, "deleteFile", "(Ljava/lang/String;)V")?;

                let in_cls = env.find_class(INPUT_STREAM_CLASS)?;
                let in_read_mid = env.get_method_id(&in_cls, "read", "([BII)I")?;
                let in_close_mid = env.get_method_id(&in_cls, "close", "()V")?;

                let out_cls = env.find_class(OUTPUT_STREAM_CLASS)?;
                let out_write_mid = env.get_method_id(&out_cls, "write", "([BII)V")?;
                let out_flush_mid = env.get_method_id(&out_cls, "flush", "()V")?;
                let out_close_mid = env.get_method_id(&out_cls, "close", "()V")?;

                Ok((
                    open_read_mid,
                    mkdirs_mid,
                    open_write_mid,
                    delete_file_mid,
                    in_read_mid,
                    in_close_mid,
                    out_write_mid,
                    out_flush_mid,
                    out_close_mid,
                ))
            })
            .map_err(|err: jni::errors::Error| {
                io::Error::other(format!("ArchiveIoBridge init failed: {err}"))
            })?;

        Ok(Rc::new(Self {
            vm,
            bridge,
            open_read_mid: mids.0,
            mkdirs_mid: mids.1,
            open_write_mid: mids.2,
            delete_file_mid: mids.3,
            in_read_mid: mids.4,
            in_close_mid: mids.5,
            out_write_mid: mids.6,
            out_flush_mid: mids.7,
            out_close_mid: mids.8,
        }))
    }

    fn open_read(self: &Rc<Self>, path: &str) -> io::Result<JniInputStreamReader> {
        let mut env = self
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        let (stream_ref, buf_ref) = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let jpath = env.new_string(path)?;
                let args = [JValue::Object(&jpath).as_jni()];
                // SAFETY: `self.bridge` is an `ArchiveIoBridge` and `open_read_mid` matches `(Ljava/lang/String;)Ljava/io/InputStream;`.
                let ret = unsafe {
                    env.call_method_unchecked(
                        self.bridge.as_obj(),
                        self.open_read_mid,
                        ReturnType::Object,
                        &args,
                    )
                }?;
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let obj = ret.l()?;
                if obj.is_null() {
                    return Ok(None);
                }
                let stream_ref = env.new_global_ref(obj)?;
                let buf_arr = env.new_byte_array(COPY_BUFFER_SIZE as jint)?;
                let buf_ref = env.new_global_ref(buf_arr)?;
                Ok(Some((stream_ref, buf_ref)))
            })
            .map_err(|err| io::Error::other(format!("ArchiveIoBridge.openRead failed: {err}")))?
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("ArchiveIoBridge.openRead returned null for {path}"),
                )
            })?;

        Ok(JniInputStreamReader {
            bridge: Rc::clone(self),
            stream: stream_ref,
            buf_arr: buf_ref,
            closed: false,
        })
    }

    fn open_write(self: &Rc<Self>, path: &str) -> io::Result<JniOutputStreamWriter> {
        let mut env = self
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        let (stream_ref, buf_ref) = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let jpath = env.new_string(path)?;
                let args = [JValue::Object(&jpath).as_jni()];
                // SAFETY: `self.bridge` is an `ArchiveIoBridge` and `open_write_mid` matches `(Ljava/lang/String;)Ljava/io/OutputStream;`.
                let ret = unsafe {
                    env.call_method_unchecked(
                        self.bridge.as_obj(),
                        self.open_write_mid,
                        ReturnType::Object,
                        &args,
                    )
                }?;
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let obj = ret.l()?;
                if obj.is_null() {
                    return Ok(None);
                }
                let stream_ref = env.new_global_ref(obj)?;
                let buf_arr = env.new_byte_array(COPY_BUFFER_SIZE as jint)?;
                let buf_ref = env.new_global_ref(buf_arr)?;
                Ok(Some((stream_ref, buf_ref)))
            })
            .map_err(|err| io::Error::other(format!("ArchiveIoBridge.openWrite failed: {err}")))?
            .ok_or_else(|| {
                io::Error::other(format!(
                    "ArchiveIoBridge.openWrite returned null for {path}"
                ))
            })?;

        Ok(JniOutputStreamWriter {
            bridge: Rc::clone(self),
            stream: stream_ref,
            buf_arr: buf_ref,
            closed: false,
        })
    }

    fn mkdirs(&self, path: &str) -> io::Result<()> {
        let mut env = self
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            let jpath = env.new_string(path)?;
            let args = [JValue::Object(&jpath).as_jni()];
            // SAFETY: `self.bridge` is an `ArchiveIoBridge` and `mkdirs_mid` matches `(Ljava/lang/String;)V`.
            unsafe {
                env.call_method_unchecked(
                    self.bridge.as_obj(),
                    self.mkdirs_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &args,
                )
            }?;
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            Ok(())
        })
        .map_err(|err| io::Error::other(format!("ArchiveIoBridge.mkdirs failed: {err}")))
    }

    fn delete_file(&self, path: &str) -> io::Result<()> {
        let mut env = self
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            let pending = if env.exception_check()? {
                let exc = env.exception_occurred()?;
                env.exception_clear()?;
                Some(exc)
            } else {
                None
            };

            let jpath = env.new_string(path)?;
            let args = [JValue::Object(&jpath).as_jni()];
            // SAFETY: `self.bridge` is an `ArchiveIoBridge` and `delete_file_mid` matches `(Ljava/lang/String;)V`.
            let call_res = unsafe {
                env.call_method_unchecked(
                    self.bridge.as_obj(),
                    self.delete_file_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &args,
                )
            };

            if let Some(exc) = pending {
                let _ = env.exception_clear();
                let _ = env.throw(exc);
                return Err(jni::errors::Error::JavaException);
            }

            call_res?;
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            Ok(())
        })
        .map_err(|err| io::Error::other(format!("ArchiveIoBridge.deleteFile failed: {err}")))
    }
}

fn close_stream_safely(vm: &JavaVM, stream: &GlobalRef, close_mid: JMethodID) {
    let Ok(mut env) = vm.get_env() else {
        return;
    };
    let _: jni::errors::Result<()> = env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
        let pending = if env.exception_check()? {
            let exc = env.exception_occurred()?;
            env.exception_clear()?;
            Some(exc)
        } else {
            None
        };

        // SAFETY: `stream` is a Java stream object and `close_mid` matches `()V`.
        let _ = unsafe {
            env.call_method_unchecked(
                stream.as_obj(),
                close_mid,
                ReturnType::Primitive(Primitive::Void),
                &[],
            )
        };
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
        if let Some(exc) = pending {
            let _ = env.throw(exc);
        }
        Ok(())
    });
}

struct JniInputStreamReader {
    bridge: Rc<IoBridgeHandle>,
    stream: GlobalRef,
    buf_arr: GlobalRef,
    closed: bool,
}

impl Read for JniInputStreamReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let want = buf.len().min(COPY_BUFFER_SIZE);
        let mut env = self
            .bridge
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        let read_res: io::Result<usize> = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let args = [
                    JValue::Object(self.buf_arr.as_obj()).as_jni(),
                    JValue::Int(0).as_jni(),
                    JValue::Int(want as jint).as_jni(),
                ];
                // SAFETY: `self.stream` is an `InputStream` and `in_read_mid` matches `([BII)I`.
                let ret = unsafe {
                    env.call_method_unchecked(
                        self.stream.as_obj(),
                        self.bridge.in_read_mid,
                        ReturnType::Primitive(Primitive::Int),
                        &args,
                    )
                }?;
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                let n = ret.i()?;
                if n <= 0 {
                    return Ok(Ok(0usize));
                }
                let count = usize::try_from(n).unwrap_or(0).min(want);
                let dst = &mut buf[..count];
                // SAFETY: `u8` and `i8` have identical layout and all bit patterns are valid.
                let dst_i8 =
                    unsafe { slice::from_raw_parts_mut(dst.as_mut_ptr().cast::<i8>(), count) };
                let jarr: &JByteArray<'_> = self.buf_arr.as_obj().into();
                env.get_byte_array_region(jarr, 0, dst_i8)?;
                if env.exception_check()? {
                    return Err(jni::errors::Error::JavaException);
                }
                Ok(Ok(count))
            })
            .map_err(|err| io::Error::other(format!("InputStream.read failed: {err}")))?;

        read_res
    }
}

impl Drop for JniInputStreamReader {
    fn drop(&mut self) {
        if !self.closed {
            self.closed = true;
            close_stream_safely(&self.bridge.vm, &self.stream, self.bridge.in_close_mid);
        }
    }
}

struct JniOutputStreamWriter {
    bridge: Rc<IoBridgeHandle>,
    stream: GlobalRef,
    buf_arr: GlobalRef,
    closed: bool,
}

impl JniOutputStreamWriter {
    fn close(&mut self) -> io::Result<()> {
        if self.closed {
            return Ok(());
        }
        self.closed = true;
        let mut env = self
            .bridge
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;
        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            // SAFETY: `self.stream` is an `OutputStream` and `out_close_mid` matches `()V`.
            unsafe {
                env.call_method_unchecked(
                    self.stream.as_obj(),
                    self.bridge.out_close_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &[],
                )
            }?;
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            Ok(())
        })
        .map_err(|err| io::Error::other(format!("OutputStream.close failed: {err}")))
    }
}

impl Write for JniOutputStreamWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let chunk_len = buf.len().min(COPY_BUFFER_SIZE);
        let mut env = self
            .bridge
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;

        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            // SAFETY: `u8` and `i8` have identical layout and all bit patterns are valid.
            let src_i8 = unsafe { slice::from_raw_parts(buf.as_ptr().cast::<i8>(), chunk_len) };
            let jarr: &JByteArray<'_> = self.buf_arr.as_obj().into();
            env.set_byte_array_region(jarr, 0, src_i8)?;
            let args = [
                JValue::Object(self.buf_arr.as_obj()).as_jni(),
                JValue::Int(0).as_jni(),
                JValue::Int(chunk_len as jint).as_jni(),
            ];
            // SAFETY: `self.stream` is an `OutputStream` and `out_write_mid` matches `([BII)V`.
            unsafe {
                env.call_method_unchecked(
                    self.stream.as_obj(),
                    self.bridge.out_write_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &args,
                )
            }?;
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            Ok(())
        })
        .map_err(|err| io::Error::other(format!("OutputStream.write failed: {err}")))?;

        Ok(chunk_len)
    }

    fn flush(&mut self) -> io::Result<()> {
        let mut env = self
            .bridge
            .vm
            .get_env()
            .map_err(|err| io::Error::other(format!("get_env failed: {err}")))?;
        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            // SAFETY: `self.stream` is an `OutputStream` and `out_flush_mid` matches `()V`.
            unsafe {
                env.call_method_unchecked(
                    self.stream.as_obj(),
                    self.bridge.out_flush_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &[],
                )
            }?;
            if env.exception_check()? {
                return Err(jni::errors::Error::JavaException);
            }
            Ok(())
        })
        .map_err(|err| io::Error::other(format!("OutputStream.flush failed: {err}")))
    }
}

impl Drop for JniOutputStreamWriter {
    fn drop(&mut self) {
        if !self.closed {
            self.closed = true;
            close_stream_safely(&self.bridge.vm, &self.stream, self.bridge.out_close_mid);
        }
    }
}

fn join_bridge_path(target_dir: &str, rel_path: &str) -> String {
    let rel = rel_path.trim_start_matches('/');
    if rel.is_empty() {
        return target_dir.to_string();
    }
    let base = target_dir.trim_end_matches('/');
    if base.is_empty() {
        format!("/{rel}")
    } else {
        format!("{base}/{rel}")
    }
}

struct JniArchiveSink {
    bridge: Rc<IoBridgeHandle>,
    target_dir: String,
}

impl JniArchiveSink {
    const fn new(bridge: Rc<IoBridgeHandle>, target_dir: String) -> Self {
        Self { bridge, target_dir }
    }

    fn resolve(&self, rel: &str) -> String {
        join_bridge_path(&self.target_dir, rel)
    }
}

impl ArchiveSink for JniArchiveSink {
    fn mkdirs(&mut self, rel_dir: &str) -> io::Result<()> {
        let full = self.resolve(rel_dir);
        self.bridge.mkdirs(&full)
    }

    fn write_file(
        &mut self,
        rel_path: &str,
        reader: &mut dyn Read,
        cancelled: &AtomicBool,
    ) -> io::Result<bool> {
        if cancelled.load(Ordering::Relaxed) {
            return Ok(false);
        }
        if let Some((parent, _)) = rel_path.rsplit_once('/')
            && !parent.is_empty()
        {
            self.mkdirs(parent)?;
        }
        let full = self.resolve(rel_path);
        let mut writer = self.bridge.open_write(&full)?;
        match archive::copy_cancellable(reader, &mut writer, cancelled) {
            Ok(true) => {
                writer.close()?;
                Ok(true)
            }
            Ok(false) => {
                drop(writer);
                let _ = self.delete_file(rel_path);
                Ok(false)
            }
            Err(err) => {
                drop(writer);
                let _ = self.delete_file(rel_path);
                Err(err)
            }
        }
    }

    fn delete_file(&mut self, rel_path: &str) -> io::Result<()> {
        let full = self.resolve(rel_path);
        self.bridge.delete_file(&full)
    }
}

struct JniSourceProvider {
    bridge: Rc<IoBridgeHandle>,
}

impl JniSourceProvider {
    const fn new(bridge: Rc<IoBridgeHandle>) -> Self {
        Self { bridge }
    }
}

impl ArchiveSourceProvider for JniSourceProvider {
    fn open_read(&mut self, source_path: &str) -> io::Result<Box<dyn Read>> {
        let reader = self.bridge.open_read(source_path)?;
        Ok(Box::new(reader))
    }
}

struct ProgressHandle {
    vm: JavaVM,
    callback: GlobalRef,
    on_progress_mid: JMethodID,
}

impl ProgressHandle {
    fn new(env: &mut JNIEnv<'_>, callback: &JObject<'_>) -> io::Result<Option<Self>> {
        if callback.is_null() {
            return Ok(None);
        }
        let vm = env
            .get_java_vm()
            .map_err(|err| io::Error::other(format!("get_java_vm failed: {err}")))?;
        let cb_ref = env
            .new_global_ref(callback)
            .map_err(|err| io::Error::other(format!("IntProgressCallback ref failed: {err}")))?;
        let on_progress_mid = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                let cls = env.find_class(INT_PROGRESS_CALLBACK_CLASS)?;
                env.get_method_id(&cls, "onProgress", "(I)V")
            })
            .map_err(|err| io::Error::other(format!("IntProgressCallback lookup failed: {err}")))?;
        Ok(Some(Self {
            vm,
            callback: cb_ref,
            on_progress_mid,
        }))
    }

    fn emit(&self, count: usize) {
        let Ok(mut env) = self.vm.get_env() else {
            return;
        };
        if env.exception_check().unwrap_or(true) {
            return;
        }
        let count_i32 = jint::try_from(count).unwrap_or(jint::MAX);
        let res: jni::errors::Result<()> = env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            let args = [JValue::Int(count_i32).as_jni()];
            // SAFETY: `self.callback` is an `IntProgressCallback` and `on_progress_mid` matches `(I)V`.
            unsafe {
                env.call_method_unchecked(
                    self.callback.as_obj(),
                    self.on_progress_mid,
                    ReturnType::Primitive(Primitive::Void),
                    &args,
                )
            }?;
            Ok(())
        });
        if let Err(err) = res {
            log::warn!("IntProgressCallback.onProgress failed: {err}");
        }
    }
}

struct TempFileGuard(PathBuf);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn throw_exception_if_none(env: &mut JNIEnv<'_>, class: &str, msg: &str) {
    match env.exception_check() {
        Ok(true) => return,
        Ok(false) => {}
        Err(err) => {
            log::error!("exception_check failed before throwing {class}: {err}");
            return;
        }
    }
    if let Err(err) = env.throw_new(class, msg) {
        log::error!("failed to throw {class} ({msg}): {err}");
    }
}

fn throw_archive_error(env: &mut JNIEnv<'_>, err: &io::Error) {
    let class = if err.kind() == io::ErrorKind::Unsupported {
        UNSUPPORTED_OP_EXCEPTION_CLASS
    } else {
        IO_EXCEPTION_CLASS
    };
    throw_exception_if_none(env, class, &err.to_string());
}

fn read_required_string(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
    label: &str,
) -> io::Result<String> {
    if value.is_null() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{label} is null"),
        ));
    }
    let s: String = env
        .get_string(value)
        .map(Into::into)
        .map_err(|err| io::Error::other(format!("failed to read {label}: {err}")))?;
    if s.is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("{label} is empty"),
        ));
    }
    Ok(s)
}

fn read_optional_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> io::Result<Option<String>> {
    if value.is_null() {
        return Ok(None);
    }
    let s: String = env
        .get_string(value)
        .map(Into::into)
        .map_err(|err| io::Error::other(format!("failed to read string: {err}")))?;
    if s.is_empty() { Ok(None) } else { Ok(Some(s)) }
}

fn build_archive_items_array(
    env: &mut JNIEnv<'_>,
    items: &[ArchiveItem],
) -> jni::errors::Result<jobjectArray> {
    let item_cls = env.find_class(NATIVE_ARCHIVE_ITEM_CLASS)?;
    let ctor_mid = env.get_method_id(&item_cls, "<init>", "(Ljava/lang/String;JZ)V")?;
    let len = jint::try_from(items.len()).unwrap_or(jint::MAX);
    let arr = env.new_object_array(len, &item_cls, JObject::null())?;

    for (idx, item) in items.iter().enumerate() {
        let Ok(i) = jint::try_from(idx) else {
            break;
        };
        env.with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
            let jname = env.new_string(&item.name)?;
            let args = [
                JValue::Object(&jname).as_jni(),
                JValue::Long(item.size).as_jni(),
                JValue::Bool(u8::from(item.is_dir)).as_jni(),
            ];
            // SAFETY: `item_cls` is `NativeArchiveItem` and `ctor_mid` matches `(Ljava/lang/String;JZ)V`.
            let obj = unsafe { env.new_object_unchecked(&item_cls, ctor_mid, &args) }?;
            env.set_object_array_element(&arr, i, &obj)?;
            Ok::<(), jni::errors::Error>(())
        })?;
    }

    Ok(arr.into_raw())
}

fn new_jlong_pair(
    env: &JNIEnv<'_>,
    first: jlong,
    second: jlong,
) -> jni::errors::Result<jlongArray> {
    let arr = env.new_long_array(2)?;
    env.set_long_array_region(&arr, 0, &[first, second])?;
    Ok(arr.into_raw())
}

fn parse_compress_sources(
    env: &mut JNIEnv<'_>,
    source_names: &JObjectArray<'_>,
    source_paths: &JObjectArray<'_>,
    source_is_dir: &JBooleanArray<'_>,
    source_sizes: &JLongArray<'_>,
) -> io::Result<Vec<CompressSource>> {
    if source_names.is_null()
        || source_paths.is_null()
        || source_is_dir.is_null()
        || source_sizes.is_null()
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "compress source arrays must not be null",
        ));
    }

    let count_raw = env
        .get_array_length(source_names)
        .map_err(|err| io::Error::other(format!("get_array_length(sourceNames) failed: {err}")))?;
    let paths_len = env
        .get_array_length(source_paths)
        .map_err(|err| io::Error::other(format!("get_array_length(sourcePaths) failed: {err}")))?;
    let dirs_len = env
        .get_array_length(source_is_dir)
        .map_err(|err| io::Error::other(format!("get_array_length(sourceIsDir) failed: {err}")))?;
    let sizes_len = env
        .get_array_length(source_sizes)
        .map_err(|err| io::Error::other(format!("get_array_length(sourceSizes) failed: {err}")))?;

    if count_raw < 0 || count_raw != paths_len || count_raw != dirs_len || count_raw != sizes_len {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "compress source arrays have mismatched lengths",
        ));
    }

    let count = usize::try_from(count_raw).unwrap_or(0);
    if count == 0 {
        return Ok(Vec::new());
    }

    let mut is_dir_buf = vec![JNI_FALSE; count];
    env.get_boolean_array_region(source_is_dir, 0, &mut is_dir_buf)
        .map_err(|err| io::Error::other(format!("get_boolean_array_region failed: {err}")))?;

    let mut sizes_buf = vec![0_i64; count];
    env.get_long_array_region(source_sizes, 0, &mut sizes_buf)
        .map_err(|err| io::Error::other(format!("get_long_array_region failed: {err}")))?;

    let mut sources = Vec::with_capacity(count);
    for idx in 0..count {
        let i = idx as jint;
        let (name, path) = env
            .with_local_frame(LOCAL_FRAME_CAPACITY, |env| {
                let name_obj = env.get_object_array_element(source_names, i)?;
                if name_obj.is_null() {
                    return Ok(None);
                }
                let jname = JString::from(name_obj);
                let name: String = env.get_string(&jname)?.into();

                let path_obj = env.get_object_array_element(source_paths, i)?;
                let path = if path_obj.is_null() {
                    None
                } else {
                    let jpath = JString::from(path_obj);
                    let s: String = env.get_string(&jpath)?.into();
                    if s.is_empty() { None } else { Some(s) }
                };
                Ok(Some((name, path)))
            })
            .map_err(|err: jni::errors::Error| {
                io::Error::other(format!("reading compress source[{idx}] failed: {err}"))
            })?
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("sourceNames[{idx}] is null"),
                )
            })?;

        sources.push(CompressSource {
            name,
            path,
            is_dir: is_dir_buf[idx] != JNI_FALSE,
            size: u64::try_from(sizes_buf[idx]).unwrap_or(0),
        });
    }

    Ok(sources)
}

struct CompressOutput<'a> {
    out_path: &'a str,
    seven_z_temp_path: Option<&'a str>,
    format: CompressFormat,
    use_direct_out: bool,
    bridge: Option<&'a Rc<IoBridgeHandle>>,
}

fn compress_sevenz_out(
    sources: &[CompressSource],
    output: &CompressOutput<'_>,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    if output.use_direct_out {
        return archive::compress_sevenz_local(
            sources,
            Path::new(output.out_path),
            provider,
            cancelled,
            on_progress,
        );
    }

    let bridge = output.bridge.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "ArchiveIoBridge is required for non-direct 7z output",
        )
    })?;
    let temp_path = output.seven_z_temp_path.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "sevenZTempPath is required for non-direct 7z output",
        )
    })?;
    let _temp_guard = TempFileGuard(PathBuf::from(temp_path));
    let res = archive::compress_sevenz_local(
        sources,
        Path::new(temp_path),
        provider,
        cancelled,
        on_progress,
    )?;
    if res.cancelled || cancelled.load(Ordering::Relaxed) {
        return Ok(CompressResult {
            files: res.files,
            cancelled: true,
        });
    }
    let mut tmp_file = File::open(temp_path)?;
    let mut writer = bridge.open_write(output.out_path)?;
    match archive::copy_cancellable(&mut tmp_file, &mut writer, cancelled) {
        Ok(true) => {
            writer.close()?;
            Ok(res)
        }
        Ok(false) => {
            drop(writer);
            let _ = bridge.delete_file(output.out_path);
            Ok(CompressResult {
                files: res.files,
                cancelled: true,
            })
        }
        Err(err) => {
            drop(writer);
            let _ = bridge.delete_file(output.out_path);
            Err(err)
        }
    }
}

fn compress_stream_out(
    sources: &[CompressSource],
    output: &CompressOutput<'_>,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    if output.use_direct_out {
        let out_file_path = Path::new(output.out_path);
        if let Some(parent) = out_file_path.parent()
            && !parent.as_os_str().is_empty()
        {
            fs::create_dir_all(parent)?;
        }
        let mut file = File::create(out_file_path)?;
        return match archive::compress_to_writer(
            sources,
            &mut file,
            output.format,
            provider,
            cancelled,
            on_progress,
        ) {
            Ok(res) if res.cancelled || cancelled.load(Ordering::Relaxed) => {
                drop(file);
                let _ = fs::remove_file(out_file_path);
                Ok(CompressResult {
                    files: res.files,
                    cancelled: true,
                })
            }
            Ok(res) => {
                file.flush()?;
                Ok(res)
            }
            Err(err) => {
                drop(file);
                let _ = fs::remove_file(out_file_path);
                Err(err)
            }
        };
    }

    let bridge = output.bridge.ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "ArchiveIoBridge is required for non-direct output",
        )
    })?;
    let mut writer = bridge.open_write(output.out_path)?;
    match archive::compress_to_writer(
        sources,
        &mut writer,
        output.format,
        provider,
        cancelled,
        on_progress,
    ) {
        Ok(res) if res.cancelled || cancelled.load(Ordering::Relaxed) => {
            drop(writer);
            let _ = bridge.delete_file(output.out_path);
            Ok(CompressResult {
                files: res.files,
                cancelled: true,
            })
        }
        Ok(res) => {
            writer.close()?;
            Ok(res)
        }
        Err(err) => {
            drop(writer);
            let _ = bridge.delete_file(output.out_path);
            Err(err)
        }
    }
}

fn run_compress_inner(
    sources: &[CompressSource],
    output: &CompressOutput<'_>,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    match output.format {
        CompressFormat::SevenZ => {
            compress_sevenz_out(sources, output, provider, cancelled, on_progress)
        }
        CompressFormat::Zip | CompressFormat::Tar => {
            compress_stream_out(sources, output, provider, cancelled, on_progress)
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeCreateCancelToken<
    'local,
>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
) -> jlong {
    jni_guard("nativeCreateCancelToken", 0, || {
        let ptr = Box::into_raw(Box::new(AtomicBool::new(false)));
        Ok(ptr as jlong)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeCancel<'local>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    token: jlong,
) {
    jni_guard_void("nativeCancel", || {
        if token != 0 {
            // SAFETY: `token` was allocated by `nativeCreateCancelToken` and has not been destroyed.
            let flag = unsafe { &*(token as *const AtomicBool) };
            flag.store(true, Ordering::Release);
        }
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeDestroyCancelToken<
    'local,
>(
    _env: JNIEnv<'local>,
    _cls: JClass<'local>,
    token: jlong,
) {
    jni_guard_void("nativeDestroyCancelToken", || {
        if token != 0 {
            // SAFETY: `token` was allocated by `nativeCreateCancelToken` and is reclaimed exactly once.
            drop(unsafe { Box::from_raw(token as *mut AtomicBool) });
        }
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeListLocal<
    'local,
>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    localPath: JString<'local>,
    pathHint: JString<'local>,
    limit: jint,
) -> jobjectArray {
    jni_guard("nativeListLocal", ptr::null_mut(), || {
        let outcome: io::Result<Vec<ArchiveItem>> = (|| {
            let local_str = read_required_string(&mut env, &localPath, "localPath")?;
            let hint_str = read_required_string(&mut env, &pathHint, "pathHint")?;
            let limit_usize = usize::try_from(limit).unwrap_or(0);
            archive::list_local(Path::new(&local_str), &hint_str, limit_usize)
        })();

        match outcome {
            Ok(items) => build_archive_items_array(&mut env, &items),
            Err(err) => {
                throw_archive_error(&mut env, &err);
                Ok(ptr::null_mut())
            }
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeExtractEntryLocal<
    'local,
>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    localPath: JString<'local>,
    pathHint: JString<'local>,
    entryName: JString<'local>,
    outPath: JString<'local>,
    maxBytes: jlong,
) {
    jni_guard_void("nativeExtractEntryLocal", || {
        let outcome: io::Result<()> = (|| {
            let local_str = read_required_string(&mut env, &localPath, "localPath")?;
            let hint_str = read_required_string(&mut env, &pathHint, "pathHint")?;
            let entry_str = read_required_string(&mut env, &entryName, "entryName")?;
            let out_str = read_required_string(&mut env, &outPath, "outPath")?;
            if maxBytes > 0 {
                let cap = usize::try_from(maxBytes).unwrap_or(usize::MAX);
                archive::extract_entry_local_bounded(
                    Path::new(&local_str),
                    &hint_str,
                    &entry_str,
                    Path::new(&out_str),
                    cap,
                )
            } else {
                archive::extract_entry_local(
                    Path::new(&local_str),
                    &hint_str,
                    &entry_str,
                    Path::new(&out_str),
                )
            }
        })();

        if let Err(err) = outcome {
            throw_archive_error(&mut env, &err);
        }
        Ok(())
    });
}

#[allow(clippy::too_many_arguments)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeExtract<
    'local,
>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    archiveLocalPath: JString<'local>,
    archivePath: JString<'local>,
    targetDir: JString<'local>,
    directFsOut: jboolean,
    ioBridge: JObject<'local>,
    cancelToken: jlong,
) -> jlongArray {
    jni_guard("nativeExtract", ptr::null_mut(), || {
        let outcome: io::Result<ExtractResult> = (|| {
            let archive_local = read_optional_string(&mut env, &archiveLocalPath)?;
            let archive_path = read_required_string(&mut env, &archivePath, "archivePath")?;
            let target_dir = read_required_string(&mut env, &targetDir, "targetDir")?;
            let use_direct_out = directFsOut != JNI_FALSE;

            let bridge = if !use_direct_out || archive_local.is_none() {
                Some(IoBridgeHandle::new(&mut env, &ioBridge)?)
            } else {
                None
            };

            let fallback_cancel = AtomicBool::new(false);
            let cancelled: &AtomicBool = if cancelToken != 0 {
                // SAFETY: caller guarantees `cancelToken` stays alive until `nativeExtract` returns.
                unsafe { &*(cancelToken as *const AtomicBool) }
            } else {
                &fallback_cancel
            };

            let mut direct_sink;
            let mut jni_sink;
            let sink: &mut dyn ArchiveSink = if use_direct_out {
                direct_sink = DirectFsSink::new(PathBuf::from(&target_dir));
                &mut direct_sink
            } else {
                let bridge_rc = bridge.as_ref().ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidInput, "ArchiveIoBridge is null")
                })?;
                jni_sink = JniArchiveSink::new(Rc::clone(bridge_rc), target_dir);
                &mut jni_sink
            };

            if let Some(local_path) = archive_local {
                archive::extract_local(Path::new(&local_path), &archive_path, sink, cancelled)
            } else {
                let bridge_rc = bridge.as_ref().ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidInput, "ArchiveIoBridge is null")
                })?;
                let reader = bridge_rc.open_read(&archive_path)?;
                archive::extract_from_read(Box::new(reader), &archive_path, sink, cancelled)
            }
        })();

        match outcome {
            Ok(res) => new_jlong_pair(&env, res.files as jlong, res.skipped as jlong),
            Err(err) => {
                throw_archive_error(&mut env, &err);
                Ok(ptr::null_mut())
            }
        }
    })
}

#[allow(clippy::too_many_arguments)]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_data_filemanager_NativeArchive_nativeCompress<
    'local,
>(
    mut env: JNIEnv<'local>,
    _cls: JClass<'local>,
    sourceNames: JObjectArray<'local>,
    sourcePaths: JObjectArray<'local>,
    sourceIsDir: JBooleanArray<'local>,
    sourceSizes: JLongArray<'local>,
    outPath: JString<'local>,
    sevenZTempPath: JString<'local>,
    format: jint,
    directFsIn: jboolean,
    directFsOut: jboolean,
    ioBridge: JObject<'local>,
    cancelToken: jlong,
    progress: JObject<'local>,
) -> jlongArray {
    jni_guard("nativeCompress", ptr::null_mut(), || {
        let outcome: io::Result<CompressResult> = (|| {
            let compress_format = match format {
                FORMAT_ZIP => CompressFormat::Zip,
                FORMAT_TAR => CompressFormat::Tar,
                FORMAT_SEVEN_Z => CompressFormat::SevenZ,
                other => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidInput,
                        format!("Unsupported compress format: {other}"),
                    ));
                }
            };
            let out_path = read_required_string(&mut env, &outPath, "outPath")?;
            let temp_path = read_optional_string(&mut env, &sevenZTempPath)?;
            let sources = parse_compress_sources(
                &mut env,
                &sourceNames,
                &sourcePaths,
                &sourceIsDir,
                &sourceSizes,
            )?;

            let use_direct_in = directFsIn != JNI_FALSE;
            let use_direct_out = directFsOut != JNI_FALSE;
            let bridge = if !use_direct_in || !use_direct_out {
                Some(IoBridgeHandle::new(&mut env, &ioBridge)?)
            } else {
                None
            };

            let progress_handle = ProgressHandle::new(&mut env, &progress)?;
            let mut on_progress = |count: usize| {
                if let Some(ref handle) = progress_handle {
                    handle.emit(count);
                }
            };

            let fallback_cancel = AtomicBool::new(false);
            let cancelled: &AtomicBool = if cancelToken != 0 {
                // SAFETY: caller guarantees `cancelToken` stays alive until `nativeCompress` returns.
                unsafe { &*(cancelToken as *const AtomicBool) }
            } else {
                &fallback_cancel
            };

            let mut direct_provider;
            let mut jni_provider;
            let provider: &mut dyn ArchiveSourceProvider = if use_direct_in {
                direct_provider = DirectFsSourceProvider;
                &mut direct_provider
            } else {
                let bridge_rc = bridge.as_ref().ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidInput, "ArchiveIoBridge is null")
                })?;
                jni_provider = JniSourceProvider::new(Rc::clone(bridge_rc));
                &mut jni_provider
            };

            let output = CompressOutput {
                out_path: &out_path,
                seven_z_temp_path: temp_path.as_deref(),
                format: compress_format,
                use_direct_out,
                bridge: bridge.as_ref(),
            };
            run_compress_inner(&sources, &output, provider, cancelled, &mut on_progress)
        })();

        match outcome {
            Ok(res) => new_jlong_pair(&env, res.files as jlong, i64::from(res.cancelled)),
            Err(err) => {
                throw_archive_error(&mut env, &err);
                Ok(ptr::null_mut())
            }
        }
    })
}
