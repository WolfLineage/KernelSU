use std::fmt;

use crate::uapi;

/// Highest valid Linux capability number (`CAP_CHECKPOINT_RESTORE` = 40).
pub const CAP_LAST_CAP: i32 = 40;

/// Maximum number of supplementary groups in `uapi::root_profile`.
pub const MAX_GROUPS: usize = uapi::KSU_MAX_GROUPS as usize;

/// Validation error while encoding a safe Rust profile into `uapi::app_profile`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProfileError {
    StringTooLong {
        field: &'static str,
        len: usize,
        max_len: usize,
    },
    InteriorNul {
        field: &'static str,
    },
    TooManyGroups {
        count: usize,
        max: usize,
    },
    InvalidCapability {
        cap: i32,
    },
}

impl fmt::Display for ProfileError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::StringTooLong {
                field,
                len,
                max_len,
            } => write!(
                f,
                "field '{field}' UTF-8 byte length {len} exceeds maximum {max_len}"
            ),
            Self::InteriorNul { field } => {
                write!(f, "field '{field}' contains an interior NUL byte")
            }
            Self::TooManyGroups { count, max } => {
                write!(f, "groups count {count} exceeds maximum {max}")
            }
            Self::InvalidCapability { cap } => {
                write!(f, "capability {cap} out of valid range 0..={CAP_LAST_CAP}")
            }
        }
    }
}

impl std::error::Error for ProfileError {}

/// Safe Rust representation of a root app profile configuration.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct RootProfile {
    pub use_default: bool,
    pub template_name: Option<String>,
    pub uid: i32,
    pub gid: i32,
    pub groups: Vec<i32>,
    pub capabilities: Vec<i32>,
    pub selinux_domain: String,
    pub namespaces: i32,
    pub flags: u64,
}

/// Safe Rust representation of a non-root app profile configuration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NonRootProfile {
    pub use_default: bool,
    pub umount_modules: bool,
}

impl Default for NonRootProfile {
    fn default() -> Self {
        Self {
            use_default: true,
            umount_modules: false,
        }
    }
}

/// Root or non-root branch of an [`AppProfile`].
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppProfileConfig {
    Root(RootProfile),
    NonRoot(NonRootProfile),
}

/// Safe Rust representation of `uapi::app_profile`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppProfile {
    pub key: String,
    pub current_uid: i32,
    pub config: AppProfileConfig,
}

impl AppProfile {
    /// Creates the default non-root profile for an app with no kernel entry.
    pub const fn default_for(key: String, current_uid: i32) -> Self {
        Self {
            key,
            current_uid,
            config: AppProfileConfig::NonRoot(NonRootProfile {
                use_default: true,
                umount_modules: false,
            }),
        }
    }

    /// Converts this safe profile into a kernel `uapi::app_profile`, validating
    /// all string byte lengths, NUL bytes, group counts, and capability numbers.
    pub fn to_uapi(&self) -> Result<uapi::app_profile, ProfileError> {
        let mut raw: uapi::app_profile = unsafe { std::mem::zeroed() };
        raw.version = uapi::KSU_APP_PROFILE_VER;
        raw.curr_uid = self.current_uid;
        copy_cstr_checked("key", &self.key, &mut raw.key)?;

        match &self.config {
            AppProfileConfig::Root(rp) => {
                raw.allow_su = true;
                let (groups, groups_count) = groups_from_slice(&rp.groups)?;
                let cap_bits = caps_to_bitmask(&rp.capabilities)?;

                let mut rp_cfg: uapi::app_profile__bindgen_ty_1__bindgen_ty_1 =
                    unsafe { std::mem::zeroed() };
                rp_cfg.use_default = rp.use_default;
                if let Some(tpl) = &rp.template_name {
                    copy_cstr_checked("template_name", tpl, &mut rp_cfg.template_name)?;
                }
                rp_cfg.profile.uid = rp.uid;
                rp_cfg.profile.gid = rp.gid;
                rp_cfg.profile.groups_count = groups_count;
                rp_cfg.profile.groups = groups;
                rp_cfg.profile.capabilities.effective = cap_bits;
                copy_cstr_checked(
                    "selinux_domain",
                    &rp.selinux_domain,
                    &mut rp_cfg.profile.selinux_domain,
                )?;
                rp_cfg.profile.namespaces = rp.namespaces;
                rp_cfg.profile.flags = rp.flags;

                raw.__bindgen_anon_1.rp_config = rp_cfg;
            }
            AppProfileConfig::NonRoot(nrp) => {
                raw.allow_su = false;
                let mut nrp_cfg: uapi::app_profile__bindgen_ty_1__bindgen_ty_2 =
                    unsafe { std::mem::zeroed() };
                nrp_cfg.use_default = nrp.use_default;
                nrp_cfg.profile.umount_modules = nrp.umount_modules;
                raw.__bindgen_anon_1.nrp_config = nrp_cfg;
            }
        }

        Ok(raw)
    }

    /// Decodes a kernel `uapi::app_profile` into a safe Rust [`AppProfile`].
    pub fn from_uapi(raw: &uapi::app_profile) -> Self {
        let key = cstr_to_string(&raw.key);
        let current_uid = raw.curr_uid;

        let config = if raw.allow_su {
            let rp_cfg = unsafe { &raw.__bindgen_anon_1.rp_config };
            let tpl = cstr_to_string(&rp_cfg.template_name);
            let template_name = (!tpl.is_empty()).then_some(tpl);
            let count = (rp_cfg.profile.groups_count as usize).min(MAX_GROUPS);
            let groups = rp_cfg.profile.groups[..count].to_vec();
            let capabilities = bitmask_to_caps(rp_cfg.profile.capabilities.effective);
            let selinux_domain = cstr_to_string(&rp_cfg.profile.selinux_domain);

            AppProfileConfig::Root(RootProfile {
                use_default: rp_cfg.use_default,
                template_name,
                uid: rp_cfg.profile.uid,
                gid: rp_cfg.profile.gid,
                groups,
                capabilities,
                selinux_domain,
                namespaces: rp_cfg.profile.namespaces,
                flags: rp_cfg.profile.flags,
            })
        } else {
            let nrp_cfg = unsafe { &raw.__bindgen_anon_1.nrp_config };
            AppProfileConfig::NonRoot(NonRootProfile {
                use_default: nrp_cfg.use_default,
                umount_modules: nrp_cfg.profile.umount_modules,
            })
        };

        Self {
            key,
            current_uid,
            config,
        }
    }
}

/// Copies a UTF-8 string into a fixed-size C char buffer, ensuring:
/// 1. No interior NUL (`\0`) bytes exist.
/// 2. The UTF-8 byte length is strictly less than `dst.len()` (leaving room for NUL).
/// 3. The destination buffer is zero-filled past the string.
#[allow(clippy::unnecessary_cast)]
pub fn copy_cstr_checked(
    field: &'static str,
    src: &str,
    dst: &mut [libc::c_char],
) -> Result<(), ProfileError> {
    let bytes = src.as_bytes();
    if bytes.contains(&0) {
        return Err(ProfileError::InteriorNul { field });
    }
    if bytes.len() >= dst.len() {
        return Err(ProfileError::StringTooLong {
            field,
            len: bytes.len(),
            max_len: dst.len().saturating_sub(1),
        });
    }
    dst.fill(0);
    for (slot, &b) in dst.iter_mut().zip(bytes) {
        *slot = b as libc::c_char;
    }
    Ok(())
}

/// Safely reads a NUL-terminated (or buffer-bounded) C char slice into a `String`.
#[allow(clippy::unnecessary_cast)]
pub fn cstr_to_string(buf: &[libc::c_char]) -> String {
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    let bytes: Vec<u8> = buf[..end].iter().map(|&c| c as u8).collect();
    String::from_utf8_lossy(&bytes).into_owned()
}

/// Validates and copies a slice of supplementary group IDs into a fixed UAPI array.
pub fn groups_from_slice(groups: &[i32]) -> Result<([i32; MAX_GROUPS], u32), ProfileError> {
    if groups.len() > MAX_GROUPS {
        return Err(ProfileError::TooManyGroups {
            count: groups.len(),
            max: MAX_GROUPS,
        });
    }
    let mut out = [0i32; MAX_GROUPS];
    out[..groups.len()].copy_from_slice(groups);
    Ok((out, groups.len() as u32))
}

/// Converts a list of Linux capability numbers (`0..=CAP_LAST_CAP`) into a bitmask.
pub fn caps_to_bitmask(caps: &[i32]) -> Result<u64, ProfileError> {
    let mut mask = 0u64;
    for &cap in caps {
        if !(0..=CAP_LAST_CAP).contains(&cap) {
            return Err(ProfileError::InvalidCapability { cap });
        }
        mask |= 1u64 << cap;
    }
    Ok(mask)
}

/// Converts a list of Linux capability numbers into a bitmask, silently skipping
/// out-of-range values (matching legacy `jni.cc` `cap_valid` behavior).
pub fn caps_to_bitmask_lossy(caps: &[i32]) -> u64 {
    let mut mask = 0u64;
    for &cap in caps {
        if (0..=CAP_LAST_CAP).contains(&cap) {
            mask |= 1u64 << cap;
        }
    }
    mask
}

/// Expands a capability bitmask into an ordered list of capability numbers in `0..=CAP_LAST_CAP`.
pub fn bitmask_to_caps(mask: u64) -> Vec<i32> {
    (0..=CAP_LAST_CAP)
        .filter(|&cap| (mask & (1u64 << cap)) != 0)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn copy_cstr_ascii_boundary() {
        let mut buf = [1 as libc::c_char; 8];
        // 7 bytes fits with trailing NUL
        assert!(copy_cstr_checked("key", "1234567", &mut buf).is_ok());
        assert_eq!(buf[7], 0);
        assert_eq!(cstr_to_string(&buf), "1234567");

        // 8 bytes leaves no room for NUL -> must fail
        assert_eq!(
            copy_cstr_checked("key", "12345678", &mut buf),
            Err(ProfileError::StringTooLong {
                field: "key",
                len: 8,
                max_len: 7,
            })
        );
    }

    #[test]
    fn copy_cstr_multibyte_utf8_boundary() {
        let mut buf = [0 as libc::c_char; 7];
        // Two 3-byte UTF-8 chars = 6 bytes < 7 -> ok
        let two_chars = "\u{4e2d}\u{6587}";
        assert_eq!(two_chars.len(), 6);
        assert!(copy_cstr_checked("key", two_chars, &mut buf).is_ok());
        assert_eq!(buf[6], 0);
        assert_eq!(cstr_to_string(&buf), two_chars);

        // Two 3-byte chars + 1 ASCII = 7 bytes == buf.len() (even though char count is 3 < 7) -> must fail
        let seven_bytes = "\u{4e2d}\u{6587}a";
        assert_eq!(seven_bytes.chars().count(), 3);
        assert_eq!(seven_bytes.len(), 7);
        assert_eq!(
            copy_cstr_checked("key", seven_bytes, &mut buf),
            Err(ProfileError::StringTooLong {
                field: "key",
                len: 7,
                max_len: 6,
            })
        );
    }

    #[test]
    fn copy_cstr_rejects_interior_nul() {
        let mut buf = [0 as libc::c_char; 16];
        assert_eq!(
            copy_cstr_checked("key", "com.app\0evil", &mut buf),
            Err(ProfileError::InteriorNul { field: "key" })
        );
        assert_eq!(
            copy_cstr_checked("key", "\0", &mut buf),
            Err(ProfileError::InteriorNul { field: "key" })
        );
        assert_eq!(
            copy_cstr_checked("key", "abc\0", &mut buf),
            Err(ProfileError::InteriorNul { field: "key" })
        );
    }

    #[test]
    fn cstr_to_string_without_nul_terminator() {
        let buf = [
            b'a' as libc::c_char,
            b'b' as libc::c_char,
            b'c' as libc::c_char,
        ];
        assert_eq!(cstr_to_string(&buf), "abc");
    }

    #[test]
    fn groups_validation_boundary() {
        let max_groups: Vec<i32> = (0..MAX_GROUPS as i32).collect();
        let (arr, count) = groups_from_slice(&max_groups).expect("exact MAX_GROUPS should succeed");
        assert_eq!(count as usize, MAX_GROUPS);
        assert_eq!(arr[0], 0);
        assert_eq!(arr[MAX_GROUPS - 1], (MAX_GROUPS - 1) as i32);

        let too_many: Vec<i32> = (0..=MAX_GROUPS as i32).collect();
        assert_eq!(
            groups_from_slice(&too_many),
            Err(ProfileError::TooManyGroups {
                count: MAX_GROUPS + 1,
                max: MAX_GROUPS,
            })
        );
    }

    #[test]
    fn capabilities_bitmask_roundtrip_and_bounds() {
        let caps = vec![0, 1, 7, 21, CAP_LAST_CAP];
        let mask = caps_to_bitmask(&caps).expect("valid caps should succeed");
        assert_eq!(bitmask_to_caps(mask), caps);

        assert_eq!(
            caps_to_bitmask(&[-1]),
            Err(ProfileError::InvalidCapability { cap: -1 })
        );
        assert_eq!(
            caps_to_bitmask(&[CAP_LAST_CAP + 1]),
            Err(ProfileError::InvalidCapability {
                cap: CAP_LAST_CAP + 1,
            })
        );

        // Lossy variant skips invalid caps
        assert_eq!(
            caps_to_bitmask_lossy(&[-1, 0, CAP_LAST_CAP, 63]),
            (1u64 << 0) | (1u64 << CAP_LAST_CAP)
        );
    }

    #[test]
    fn app_profile_root_roundtrip() {
        let profile = AppProfile {
            key: "com.example.rootapp".to_string(),
            current_uid: 10234,
            config: AppProfileConfig::Root(RootProfile {
                use_default: false,
                template_name: Some("custom_tpl".to_string()),
                uid: 0,
                gid: 0,
                groups: vec![0, 1000, 3003],
                capabilities: vec![0, 12, 21, CAP_LAST_CAP],
                selinux_domain: "u:r:su:s0".to_string(),
                namespaces: 1,
                flags: u64::from(uapi::FLAG_KSU_NO_NEW_PRIVS),
            }),
        };

        let raw = profile.to_uapi().expect("root profile should encode");
        assert_eq!(raw.version, uapi::KSU_APP_PROFILE_VER);
        assert!(raw.allow_su);

        let decoded = AppProfile::from_uapi(&raw);
        assert_eq!(decoded, profile);
    }

    #[test]
    fn app_profile_non_root_roundtrip() {
        let profile = AppProfile {
            key: "com.example.normal".to_string(),
            current_uid: 10456,
            config: AppProfileConfig::NonRoot(NonRootProfile {
                use_default: false,
                umount_modules: true,
            }),
        };

        let raw = profile.to_uapi().expect("non-root profile should encode");
        assert_eq!(raw.version, uapi::KSU_APP_PROFILE_VER);
        assert!(!raw.allow_su);

        let decoded = AppProfile::from_uapi(&raw);
        assert_eq!(decoded, profile);
    }

    #[test]
    fn app_profile_from_uapi_clamps_excessive_groups_count() {
        let mut raw: uapi::app_profile = unsafe { std::mem::zeroed() };
        raw.version = uapi::KSU_APP_PROFILE_VER;
        raw.allow_su = true;
        raw.__bindgen_anon_1.rp_config.profile.groups_count = 999;
        let decoded = AppProfile::from_uapi(&raw);
        match decoded.config {
            AppProfileConfig::Root(rp) => assert_eq!(rp.groups.len(), MAX_GROUPS),
            AppProfileConfig::NonRoot(_) => panic!("expected root profile"),
        }
    }
}
