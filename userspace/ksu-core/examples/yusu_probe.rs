#[cfg(target_os = "android")]
fn main() {
    use ksu_core::driver::{self, DriverFdMode};
    use ksu_core::supercall;

    driver::setup_sigsys_handler();
    driver::set_mode(DriverFdMode::ScanOrReboot);

    let info = supercall::get_info();
    let version = supercall::get_version();
    let kernel_uapi = supercall::get_kernel_uapi_version();
    let manager_uapi = supercall::get_manager_uapi_version();
    let allow_list_count = supercall::get_allow_list_count();
    let safe_mode = supercall::is_safe_mode();
    let lkm_mode = supercall::is_lkm_mode();
    let lkm_bundled = supercall::is_lkm_bundled();
    let late_load_mode = supercall::is_late_load_mode();
    let is_manager = supercall::is_manager();
    let is_pr_build = supercall::is_pr_build();
    let uid_2000_umount = supercall::uid_should_umount(2000);
    let su_enabled = supercall::is_su_enabled();
    let kernel_umount_enabled = supercall::is_kernel_umount_enabled();
    let selinux_hide_enabled = supercall::is_selinux_hide_enabled();

    println!("info.version={}", info.version);
    println!("info.flags=0x{:x}", info.flags);
    println!("info.features={}", info.features);
    println!("info.uapi_version={}", info.uapi_version);
    println!("version={version}");
    println!("kernel_uapi_version={kernel_uapi}");
    println!("manager_uapi_version={manager_uapi}");
    println!("allow_list_count={allow_list_count}");
    println!("is_safe_mode={safe_mode}");
    println!("is_lkm_mode={lkm_mode}");
    println!("is_lkm_bundled={lkm_bundled}");
    println!("is_late_load_mode={late_load_mode}");
    println!("is_manager={is_manager}");
    println!("is_pr_build={is_pr_build}");
    println!("uid_should_umount_2000={uid_2000_umount}");
    println!("is_su_enabled={su_enabled}");
    println!("is_kernel_umount_enabled={kernel_umount_enabled}");
    println!("is_selinux_hide_enabled={selinux_hide_enabled}");
}

#[cfg(not(target_os = "android"))]
fn main() {
    eprintln!("yusu_probe is only supported on Android targets");
}
