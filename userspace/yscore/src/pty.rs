#![allow(non_snake_case)]

use std::ffi::CString;
use std::io;
use std::ptr;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JObjectArray, JString};
use jni::sys::{JNI_FALSE, jboolean, jbyteArray, jint, jlong};

use crate::jni_guard;

const READ_BUFFER_SIZE: usize = 16_384;
const WRITE_POLL_TIMEOUT_MS: libc::c_int = 250;

struct PtyHandle {
    master: libc::c_int,
    child: libc::pid_t,
}

const fn make_winsize(cols: jint, rows: jint) -> libc::winsize {
    libc::winsize {
        ws_row: if rows > 0 { rows as u16 } else { 24 },
        ws_col: if cols > 0 { cols as u16 } else { 80 },
        ws_xpixel: 0,
        ws_ypixel: 0,
    }
}

fn open_pty_pair() -> io::Result<(libc::c_int, libc::c_int)> {
    let master = unsafe { libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY) };
    if master < 0 {
        return Err(io::Error::last_os_error());
    }

    if unsafe { libc::grantpt(master) } != 0 || unsafe { libc::unlockpt(master) } != 0 {
        let err = io::Error::last_os_error();
        unsafe { libc::close(master) };
        return Err(err);
    }

    let mut name_buf = [0 as libc::c_char; 128];
    let rc = unsafe { libc::ptsname_r(master, name_buf.as_mut_ptr(), name_buf.len()) };
    if rc != 0 {
        let err = io::Error::from_raw_os_error(rc);
        unsafe { libc::close(master) };
        return Err(err);
    }

    let slave = unsafe { libc::open(name_buf.as_ptr(), libc::O_RDWR | libc::O_NOCTTY) };
    if slave < 0 {
        let err = io::Error::last_os_error();
        unsafe { libc::close(master) };
        return Err(err);
    }

    Ok((master, slave))
}

fn to_cstring_truncating_nul(s: &str) -> CString {
    let bytes = s.as_bytes();
    let end = bytes.iter().position(|&b| b == 0).unwrap_or(bytes.len());
    // SAFETY: `bytes[..end]` contains no interior NUL bytes.
    CString::new(&bytes[..end]).unwrap_or_default()
}

fn marshal_argv(
    env: &mut JNIEnv<'_>,
    argv: &JObjectArray<'_>,
) -> jni::errors::Result<Vec<CString>> {
    if argv.is_null() {
        return Ok(Vec::new());
    }
    let count = env.get_array_length(argv)?;
    if count <= 0 {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(count as usize);
    for i in 0..count {
        let maybe_arg = env.with_local_frame(8, |env| -> jni::errors::Result<Option<CString>> {
            let elem = env.get_object_array_element(argv, i)?;
            if elem.is_null() {
                return Ok(None);
            }
            let jstr = JString::from(elem);
            let s: String = env.get_string(&jstr)?.into();
            Ok(Some(to_cstring_truncating_nul(&s)))
        })?;
        if let Some(arg) = maybe_arg {
            out.push(arg);
        }
    }
    Ok(out)
}

#[unsafe(no_mangle)]
#[allow(clippy::unnecessary_cast)]
pub extern "system" fn Java_com_vorthas_yusu_ui_screen_terminal_Pty_nativeOpen<'local>(
    mut env: JNIEnv<'local>,
    _clazz: JClass<'local>,
    argv: JObjectArray<'local>,
    cols: jint,
    rows: jint,
) -> jlong {
    jni_guard("Pty.nativeOpen", 0, || {
        // Marshal all JNI strings and build null-terminated argv arrays BEFORE fork()
        // so the forked child performs zero heap allocations and zero JVM calls.
        let c_args = marshal_argv(&mut env, &argv)?;
        let mut c_ptrs: Vec<*const libc::c_char> = c_args.iter().map(|arg| arg.as_ptr()).collect();
        c_ptrs.push(ptr::null());

        let fallback_argv: [*const libc::c_char; 2] = [c"/system/bin/sh".as_ptr(), ptr::null()];

        let (master, slave) = match open_pty_pair() {
            Ok(pair) => pair,
            Err(err) => {
                log::error!("open_pty_pair failed: {err}");
                return Ok(0);
            }
        };

        let ws = make_winsize(cols, rows);
        unsafe {
            libc::ioctl(slave, libc::TIOCSWINSZ as libc::Ioctl, &raw const ws);
        }

        let child = unsafe { libc::fork() };
        if child < 0 {
            log::error!("fork failed: {}", io::Error::last_os_error());
            unsafe {
                libc::close(master);
                libc::close(slave);
            }
            return Ok(0);
        }

        if child == 0 {
            // Child process: async-signal-safe libc calls only.
            unsafe {
                libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGHUP, 0, 0, 0);
                libc::setsid();
                libc::ioctl(slave, libc::TIOCSCTTY as libc::Ioctl, 0 as libc::c_int);
                libc::dup2(slave, libc::STDIN_FILENO);
                libc::dup2(slave, libc::STDOUT_FILENO);
                libc::dup2(slave, libc::STDERR_FILENO);
                if slave > libc::STDERR_FILENO {
                    libc::close(slave);
                }
                libc::close(master);

                if !c_args.is_empty() {
                    libc::execvp(c_ptrs[0], c_ptrs.as_ptr());
                }
                libc::execvp(fallback_argv[0], fallback_argv.as_ptr());
                libc::_exit(127);
            }
        }

        unsafe {
            libc::close(slave);
            let flags = libc::fcntl(master, libc::F_GETFL, 0);
            if flags >= 0 {
                libc::fcntl(master, libc::F_SETFL, flags | libc::O_NONBLOCK);
            }
        }

        let handle = Box::new(PtyHandle { master, child });
        Ok(Box::into_raw(handle) as jlong)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_ui_screen_terminal_Pty_nativeRead<'local>(
    env: JNIEnv<'local>,
    _clazz: JClass<'local>,
    native_handle: jlong,
) -> jbyteArray {
    jni_guard("Pty.nativeRead", ptr::null_mut(), || {
        if native_handle == 0 {
            return Ok(ptr::null_mut());
        }
        let handle = unsafe { &*(native_handle as *const PtyHandle) };
        if handle.master < 0 {
            return Ok(ptr::null_mut());
        }

        let mut buffer = [0u8; READ_BUFFER_SIZE];
        let count = unsafe { libc::read(handle.master, buffer.as_mut_ptr().cast(), buffer.len()) };
        if count > 0 {
            return Ok(env
                .byte_array_from_slice(&buffer[..count as usize])?
                .into_raw());
        }
        if count == 0 {
            return Ok(ptr::null_mut());
        }
        let errno = io::Error::last_os_error().raw_os_error().unwrap_or(0);
        if errno == libc::EIO {
            return Ok(ptr::null_mut());
        }
        // EAGAIN / EWOULDBLOCK: no data available right now.
        Ok(env.new_byte_array(0)?.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_ui_screen_terminal_Pty_nativeWrite<'local>(
    env: JNIEnv<'local>,
    _clazz: JClass<'local>,
    native_handle: jlong,
    data: JByteArray<'local>,
) -> jint {
    jni_guard("Pty.nativeWrite", -1, || {
        if native_handle == 0 || data.is_null() {
            return Ok(-1);
        }
        let handle = unsafe { &*(native_handle as *const PtyHandle) };
        if handle.master < 0 {
            return Ok(-1);
        }

        let bytes = env.convert_byte_array(&data)?;
        let mut written = 0usize;
        while written < bytes.len() {
            let mut pfd = libc::pollfd {
                fd: handle.master,
                events: libc::POLLOUT,
                revents: 0,
            };
            let ready = unsafe { libc::poll(&raw mut pfd, 1, WRITE_POLL_TIMEOUT_MS) };
            if ready < 0 {
                if io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                    continue;
                }
                break;
            }
            if ready == 0 {
                break;
            }

            let count = unsafe {
                libc::write(
                    handle.master,
                    bytes[written..].as_ptr().cast(),
                    bytes.len() - written,
                )
            };
            if count > 0 {
                written += count as usize;
                continue;
            }
            if count < 0 && io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        Ok(written as jint)
    })
}

#[unsafe(no_mangle)]
#[allow(clippy::unnecessary_cast)]
pub extern "system" fn Java_com_vorthas_yusu_ui_screen_terminal_Pty_nativeResize(
    _env: JNIEnv<'_>,
    _clazz: JClass<'_>,
    native_handle: jlong,
    cols: jint,
    rows: jint,
) -> jboolean {
    if native_handle == 0 {
        return JNI_FALSE;
    }
    let handle = unsafe { &*(native_handle as *const PtyHandle) };
    if handle.master < 0 {
        return JNI_FALSE;
    }
    let ws = make_winsize(cols, rows);
    let rc = unsafe {
        libc::ioctl(
            handle.master,
            libc::TIOCSWINSZ as libc::Ioctl,
            &raw const ws,
        )
    };
    jboolean::from(rc == 0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_vorthas_yusu_ui_screen_terminal_Pty_nativeClose(
    _env: JNIEnv<'_>,
    _clazz: JClass<'_>,
    native_handle: jlong,
) {
    if native_handle == 0 {
        return;
    }
    let handle = unsafe { Box::from_raw(native_handle as *mut PtyHandle) };
    if handle.child > 0 {
        unsafe {
            libc::kill(handle.child, libc::SIGHUP);
            libc::kill(handle.child, libc::SIGTERM);
        }
    }
    if handle.master >= 0 {
        unsafe {
            libc::close(handle.master);
        }
    }
    if handle.child > 0 {
        unsafe {
            libc::waitpid(handle.child, ptr::null_mut(), libc::WNOHANG);
        }
    }
    drop(handle);
}
