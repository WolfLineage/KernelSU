pub mod format;
pub mod read;
#[cfg(test)]
mod tests;
pub mod write;

use std::fs::{self, File};
use std::io::{self, Read};
use std::path::PathBuf;
use std::sync::atomic::AtomicBool;

pub use format::{
    ArchiveKind, archive_base_name, archive_kind, is_single_compressed, is_tar_variant,
    sanitize_entry, single_entry_name,
};
pub use read::{
    extract_entry_local, extract_entry_local_bounded, extract_from_read, extract_local,
    extract_sevenz_local, list_local,
};
pub use write::{compress_sevenz_local, compress_to_writer, copy_cancellable};

pub const RAR_UNSUPPORTED_MSG: &str = "当前构建不支持 RAR 格式";
pub const COPY_BUFFER_SIZE: usize = 64 * 1024;
pub const DEFAULT_PREVIEW_MAX_BYTES: usize = 32 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ArchiveItem {
    pub name: String,
    pub size: i64,
    pub is_dir: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompressFormat {
    Zip,
    Tar,
    SevenZ,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CompressSource {
    pub name: String,
    pub path: Option<String>,
    pub is_dir: bool,
    pub size: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct ExtractResult {
    pub files: usize,
    pub skipped: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct CompressResult {
    pub files: usize,
    pub cancelled: bool,
}

pub trait ArchiveSink {
    fn mkdirs(&mut self, rel_dir: &str) -> io::Result<()>;

    fn write_file(
        &mut self,
        rel_path: &str,
        reader: &mut dyn Read,
        cancelled: &AtomicBool,
    ) -> io::Result<bool>;

    fn delete_file(&mut self, rel_path: &str) -> io::Result<()>;
}

pub trait ArchiveSourceProvider {
    fn open_read(&mut self, source_path: &str) -> io::Result<Box<dyn Read>>;
}

/// Fast-path filesystem sink writing directly into a local target root directory.
#[derive(Debug, Clone)]
pub struct DirectFsSink {
    root: PathBuf,
}

impl DirectFsSink {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into() }
    }

    fn resolve(&self, rel: &str) -> PathBuf {
        if rel.is_empty() {
            self.root.clone()
        } else {
            self.root.join(rel)
        }
    }
}

impl ArchiveSink for DirectFsSink {
    fn mkdirs(&mut self, rel_dir: &str) -> io::Result<()> {
        fs::create_dir_all(self.resolve(rel_dir))
    }

    fn write_file(
        &mut self,
        rel_path: &str,
        reader: &mut dyn Read,
        cancelled: &AtomicBool,
    ) -> io::Result<bool> {
        let full = self.resolve(rel_path);
        if let Some(parent) = full.parent() {
            fs::create_dir_all(parent)?;
        }
        let result = {
            let mut file = File::create(&full)?;
            copy_cancellable(reader, &mut file, cancelled)
        };
        match result {
            Ok(true) => Ok(true),
            Ok(false) => {
                let _ = self.delete_file(rel_path);
                Ok(false)
            }
            Err(err) => {
                let _ = self.delete_file(rel_path);
                Err(err)
            }
        }
    }

    fn delete_file(&mut self, rel_path: &str) -> io::Result<()> {
        match fs::remove_file(self.resolve(rel_path)) {
            Ok(()) => Ok(()),
            Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(err) => Err(err),
        }
    }
}

/// Fast-path source provider opening local files directly via `std::fs::File`.
#[derive(Debug, Default, Clone, Copy)]
pub struct DirectFsSourceProvider;

impl ArchiveSourceProvider for DirectFsSourceProvider {
    fn open_read(&mut self, source_path: &str) -> io::Result<Box<dyn Read>> {
        Ok(Box::new(File::open(source_path)?))
    }
}
