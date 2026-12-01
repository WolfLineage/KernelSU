#![allow(clippy::unreadable_literal)]

use std::cell::Cell;
use std::fs;
use std::io;
use std::os::fd::RawFd;
use std::sync::atomic::{AtomicI32, AtomicU8, Ordering};

use crate::uapi;

/// XOR `0x40` encoded `[yusu_drv]`.
const DRV_MARKER_ENC: [u8; 10] = [0x1B, 0x39, 0x35, 0x33, 0x35, 0x1F, 0x24, 0x32, 0x36, 0x1D];

/// XOR `0x40` encoded `[yusu_drv_su]`.
const SU_DRV_MARKER_ENC: [u8; 13] = [
    0x1B, 0x39, 0x35, 0x33, 0x35, 0x1F, 0x24, 0x32, 0x36, 0x1F, 0x33, 0x35, 0x1D,
];

const MODE_SCAN_ONLY: u8 = 0;
const MODE_SCAN_OR_REBOOT: u8 = 1;

#[cfg(feature = "ksud-calls")]
const DEFAULT_MODE: u8 = MODE_SCAN_OR_REBOOT;
#[cfg(not(feature = "ksud-calls"))]
const DEFAULT_MODE: u8 = MODE_SCAN_ONLY;

static DRIVER_MODE: AtomicU8 = AtomicU8::new(DEFAULT_MODE);
static DRIVER_FD: AtomicI32 = AtomicI32::new(-1);

/// Controls how the kernel driver file descriptor is discovered.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DriverFdMode {
    /// Manager mode: scans `/proc/self/fd` only, never invokes `SYS_reboot`.
    ScanOnly,
    /// Daemon mode: prefers `[yusu_drv_su]`, falls back to `[yusu_drv]`,
    /// then installs via `SYS_reboot` with `SIGSYS` protection.
    ScanOrReboot,
}

/// Configures the global driver FD discovery mode.
pub fn set_mode(mode: DriverFdMode) {
    let raw = match mode {
        DriverFdMode::ScanOnly => MODE_SCAN_ONLY,
        DriverFdMode::ScanOrReboot => MODE_SCAN_OR_REBOOT,
    };
    DRIVER_MODE.store(raw, Ordering::Release);
}

/// Returns the current global driver FD discovery mode.
pub fn mode() -> DriverFdMode {
    match DRIVER_MODE.load(Ordering::Acquire) {
        MODE_SCAN_OR_REBOOT => DriverFdMode::ScanOrReboot,
        _ => DriverFdMode::ScanOnly,
    }
}

/// Decodes a XOR `0x40` obfuscated marker onto a caller-provided stack buffer
/// without allowing LLVM to fold the plaintext into `.rodata`.
pub(crate) fn decode_marker<'a>(enc: &[u8], buf: &'a mut [u8]) -> &'a str {
    let key = core::hint::black_box(0x40u8);
    let len = enc.len().min(buf.len());
    for (dst, &b) in buf[..len].iter_mut().zip(&enc[..len]) {
        *dst = core::hint::black_box(b) ^ key;
    }
    core::str::from_utf8(&buf[..len]).unwrap_or("")
}

// SIGSYS handling for seccomp-restricted SYS_reboot probes.
std::thread_local! {
    #[allow(clippy::missing_const_for_thread_local)]
    static SVC_IN_FLIGHT: Cell<bool> = const { Cell::new(false) };
    #[allow(clippy::missing_const_for_thread_local)]
    static SIGSYS_OCCURRED: Cell<bool> = const { Cell::new(false) };
}

const SYS_SECCOMP: libc::c_int = 1;

fn with_svc_call<F, R>(call: F) -> R
where
    F: FnOnce() -> R,
{
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(true));
    let result = call();
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(false));
    result
}

fn take_sigsys_occurred() -> bool {
    SIGSYS_OCCURRED.with(|occurred| occurred.replace(false))
}

extern "C" fn sigsys_handler(
    _sig: libc::c_int,
    info: *mut libc::siginfo_t,
    ctx: *mut libc::c_void,
) {
    unsafe {
        if info.is_null() || ctx.is_null() || (*info).si_code != SYS_SECCOMP {
            return;
        }
        if SVC_IN_FLIGHT.with(Cell::get) {
            SIGSYS_OCCURRED.with(|occurred| occurred.set(true));
        }

        #[cfg(not(target_arch = "riscv64"))]
        let ucontext = ctx.cast::<libc::ucontext_t>();
        #[cfg(target_arch = "aarch64")]
        {
            (*ucontext).uc_mcontext.regs[0] = (-libc::EPERM) as u64;
        }
        #[cfg(target_arch = "x86_64")]
        {
            let rax = libc::REG_RAX as usize;
            (*ucontext).uc_mcontext.gregs[rax] = i64::from(-libc::EPERM);
        }
        #[cfg(target_arch = "riscv64")]
        {
            let ucontext = ctx.cast::<uapi::ucontext_t>();
            (*ucontext).uc_mcontext.__gregs[uapi::REG_A0 as usize] =
                (-libc::EPERM) as libc::c_ulong;
        }
    }
}

/// Installs a `SIGSYS` handler so seccomp-blocked `SYS_reboot` probes return
/// `-EPERM` instead of terminating the process.
pub fn setup_sigsys_handler() {
    unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_flags = libc::SA_SIGINFO;
        sa.sa_sigaction = sigsys_handler as *const () as usize;
        libc::sigemptyset(std::ptr::addr_of_mut!(sa.sa_mask));
        if libc::sigaction(libc::SIGSYS, std::ptr::addr_of!(sa), std::ptr::null_mut()) != 0 {
            let error = io::Error::last_os_error();
            log::warn!("Failed to set SIGSYS handler: {error}");
        }
    }
}

fn scan_driver_fd(mode: DriverFdMode) -> io::Result<Option<RawFd>> {
    let mut drv_buf = [0u8; 16];
    let drv_marker = decode_marker(&DRV_MARKER_ENC, &mut drv_buf);

    let mut su_buf = [0u8; 16];
    let su_marker = if mode == DriverFdMode::ScanOrReboot {
        Some(decode_marker(&SU_DRV_MARKER_ENC, &mut su_buf))
    } else {
        None
    };

    let fd_dir = fs::read_dir("/proc/self/fd")?;
    let mut driver_fd = None;

    for entry in fd_dir.flatten() {
        let Ok(fd_num) = entry.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        if fd_num < 0 {
            continue;
        }
        let link_path = format!("/proc/self/fd/{fd_num}");
        let Ok(target) = fs::read_link(&link_path) else {
            continue;
        };
        let target_str = target.to_string_lossy();
        let base = target_str.rsplit('/').next().unwrap_or(&target_str);

        if let Some(su) = su_marker {
            if base.strip_prefix("anon_inode:") == Some(su) {
                return Ok(Some(fd_num));
            }
            if base.strip_prefix("anon_inode:") == Some(drv_marker) {
                driver_fd = Some(fd_num);
            }
        } else if base.contains(drv_marker) {
            return Ok(Some(fd_num));
        }
    }

    Ok(driver_fd)
}

fn install_driver_fd_via_reboot() -> Option<RawFd> {
    let mut fd: RawFd = -1;
    with_svc_call(|| unsafe {
        libc::syscall(
            libc::SYS_reboot,
            uapi::KSU_INSTALL_MAGIC1,
            uapi::KSU_INSTALL_MAGIC2,
            0,
            &raw mut fd,
        )
    });
    if take_sigsys_occurred() {
        eprintln!("KernelSU driver install syscall was blocked by seccomp");
        log::error!("KernelSU driver install syscall was blocked by seccomp");
    }
    (fd >= 0).then_some(fd)
}

fn discover_driver_fd(mode: DriverFdMode) -> Option<RawFd> {
    let scanned = scan_driver_fd(mode).ok().flatten();
    if scanned.is_some() {
        return scanned;
    }
    match mode {
        DriverFdMode::ScanOnly => None,
        DriverFdMode::ScanOrReboot => install_driver_fd_via_reboot(),
    }
}

/// Scans `/proc/self/fd` and caches an inherited driver FD if none is cached yet.
pub fn claim_inherited_driver_fd() -> io::Result<()> {
    if DRIVER_FD.load(Ordering::Acquire) < 0
        && let Some(fd) = scan_driver_fd(DriverFdMode::ScanOrReboot)?
    {
        DRIVER_FD.store(fd, Ordering::Release);
    }
    Ok(())
}

/// Returns the cached driver FD, retrying discovery whenever the cached FD is `< 0`.
pub fn get_driver_fd() -> io::Result<RawFd> {
    let cached = DRIVER_FD.load(Ordering::Acquire);
    if cached >= 0 {
        return Ok(cached);
    }

    if let Some(fd) = discover_driver_fd(mode())
        && fd >= 0
    {
        DRIVER_FD.store(fd, Ordering::Release);
        return Ok(fd);
    }

    Err(io::Error::from_raw_os_error(libc::EBADF))
}

/// Executes a raw ioctl against the kernel driver FD, preserving the exact OS errno.
pub(crate) fn ksuctl<T>(request: u32, arg: *mut T) -> io::Result<i32> {
    let fd = get_driver_fd()?;
    let ret = unsafe { libc::ioctl(fd as libc::c_int, request as libc::Ioctl, arg) };
    if ret < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(ret)
}

/// Legacy `prctl(0xDEADBEEF, 2, ...)` info query for pre-supercall kernels.
pub fn legacy_get_info() -> (i32, i32) {
    let mut version: i32 = -1;
    let mut flags: i32 = 0;
    let mut result: i32 = 0;
    unsafe {
        libc::prctl(
            0xDEAD_BEEF_u32 as libc::c_int,
            2,
            &raw mut version,
            &raw mut flags,
            &raw mut result,
        );
    }
    (version, flags)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decode_drv_marker_roundtrip() {
        let mut buf = [0u8; 16];
        let decoded = decode_marker(&DRV_MARKER_ENC, &mut buf);
        let expected: String = ['[', 'y', 'u', 's', 'u', '_', 'd', 'r', 'v', ']']
            .into_iter()
            .collect();
        assert_eq!(decoded, expected);
    }

    #[test]
    fn decode_su_drv_marker_roundtrip() {
        let mut buf = [0u8; 16];
        let decoded = decode_marker(&SU_DRV_MARKER_ENC, &mut buf);
        let expected: String = [
            '[', 'y', 'u', 's', 'u', '_', 'd', 'r', 'v', '_', 's', 'u', ']',
        ]
        .into_iter()
        .collect();
        assert_eq!(decoded, expected);
    }

    #[test]
    fn decode_marker_respects_small_buffer() {
        let mut small = [0u8; 4];
        let decoded = decode_marker(&DRV_MARKER_ENC, &mut small);
        assert_eq!(decoded.len(), 4);
        assert_eq!(decoded, "[yus");
    }

    #[test]
    fn driver_mode_toggle() {
        let prev = mode();
        set_mode(DriverFdMode::ScanOnly);
        assert_eq!(mode(), DriverFdMode::ScanOnly);
        set_mode(DriverFdMode::ScanOrReboot);
        assert_eq!(mode(), DriverFdMode::ScanOrReboot);
        set_mode(prev);
    }
}
