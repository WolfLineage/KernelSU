#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ArchiveKind {
    Zip,
    Tar,
    Gzip,
    Bzip2,
    Xz,
    SevenZ,
    Rar,
}

const ARCHIVE_SUFFIXES: &[(&str, ArchiveKind)] = &[
    (".zip", ArchiveKind::Zip),
    (".apk", ArchiveKind::Zip),
    (".apks", ArchiveKind::Zip),
    (".jar", ArchiveKind::Zip),
    (".aar", ArchiveKind::Zip),
    (".war", ArchiveKind::Zip),
    (".xapk", ArchiveKind::Zip),
    (".mtz", ArchiveKind::Zip),
    (".tar.gz", ArchiveKind::Gzip),
    (".tgz", ArchiveKind::Gzip),
    (".tar", ArchiveKind::Tar),
    (".gz", ArchiveKind::Gzip),
    (".gzip", ArchiveKind::Gzip),
    (".tar.bz2", ArchiveKind::Bzip2),
    (".tbz2", ArchiveKind::Bzip2),
    (".bz2", ArchiveKind::Bzip2),
    (".tar.xz", ArchiveKind::Xz),
    (".txz", ArchiveKind::Xz),
    (".xz", ArchiveKind::Xz),
    (".7z", ArchiveKind::SevenZ),
    (".rar", ArchiveKind::Rar),
];

const TAR_VARIANT_SUFFIXES: &[&str] = &[".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz"];

fn file_basename(path: &str) -> &str {
    path.rsplit(['/', '\\']).next().unwrap_or(path)
}

/// Identifies the archive format from the filename using longest-suffix priority.
pub fn archive_kind(path: &str) -> Option<ArchiveKind> {
    let lower = file_basename(path).to_ascii_lowercase();
    ARCHIVE_SUFFIXES
        .iter()
        .find(|(suffix, _)| lower.ends_with(suffix))
        .map(|(_, kind)| *kind)
}

/// Returns true when the path refers to a compressed tar archive (e.g. `.tar.gz`, `.tgz`, `.txz`).
pub fn is_tar_variant(path: &str) -> bool {
    let lower = file_basename(path).to_ascii_lowercase();
    TAR_VARIANT_SUFFIXES
        .iter()
        .any(|suffix| lower.ends_with(suffix))
}

/// Returns true when the path is a single-stream compressed file (`.gz`, `.gzip`, `.bz2`, `.xz`)
/// rather than a compressed tar archive.
pub fn is_single_compressed(path: &str) -> bool {
    matches!(
        archive_kind(path),
        Some(ArchiveKind::Gzip | ArchiveKind::Bzip2 | ArchiveKind::Xz)
    ) && !is_tar_variant(path)
}

/// Returns the archive filename without its (possibly compound) extension.
/// Guards empty, `"."`, and `".."` results to `"archive"`.
pub fn archive_base_name(path: &str) -> String {
    let base = file_basename(path);
    let lower = base.to_ascii_lowercase();
    let suffix = ARCHIVE_SUFFIXES
        .iter()
        .find(|(s, _)| lower.ends_with(s))
        .map(|(s, _)| *s);
    let stripped = suffix.map_or(base, |s| &base[..base.len() - s.len()]);
    let trimmed = stripped.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        "archive".to_string()
    } else {
        trimmed.to_string()
    }
}

/// Returns the synthesized entry filename for a single-stream compressed file.
pub fn single_entry_name(path: &str) -> String {
    let base = archive_base_name(path);
    if base.is_empty() {
        "entry.bin".to_string()
    } else {
        base
    }
}

/// Normalizes `\` to `/`, rejects leading `/`, and strips empty / `.` / `..` segments.
/// Returns `None` when no safe relative segments remain.
pub fn sanitize_entry(raw: &str) -> Option<String> {
    let normalized = raw.replace('\\', "/");
    if normalized.starts_with('/') {
        return None;
    }
    let parts: Vec<&str> = normalized
        .split('/')
        .filter(|seg| !seg.is_empty() && *seg != "." && *seg != "..")
        .collect();
    if parts.is_empty() {
        None
    } else {
        Some(parts.join("/"))
    }
}
