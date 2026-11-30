use std::fs;
use std::io::{self, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use sevenz_rust2::{ArchiveEntry as SevenZEntry, ArchiveWriter as SevenZWriter};
use zip::result::ZipError;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

use super::{
    ArchiveSourceProvider, COPY_BUFFER_SIZE, CompressFormat, CompressResult, CompressSource,
};

fn zip_err_to_io(err: ZipError) -> io::Error {
    match err {
        ZipError::Io(io_err) => io_err,
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

fn sevenz_err_to_io(err: sevenz_rust2::Error) -> io::Error {
    match err {
        sevenz_rust2::Error::Io(io_err, _) | sevenz_rust2::Error::FileOpen(io_err, _) => io_err,
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

/// Copies bytes from `reader` to `writer` in 64 KiB chunks while polling `cancelled`.
/// Returns `Ok(true)` if EOF was reached without cancellation, or `Ok(false)` if cancelled.
pub fn copy_cancellable(
    reader: &mut dyn Read,
    writer: &mut dyn Write,
    cancelled: &AtomicBool,
) -> io::Result<bool> {
    let mut buf = vec![0u8; COPY_BUFFER_SIZE];
    loop {
        if cancelled.load(Ordering::Relaxed) {
            return Ok(false);
        }
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        if cancelled.load(Ordering::Relaxed) {
            return Ok(false);
        }
        writer.write_all(&buf[..n])?;
    }
    Ok(!cancelled.load(Ordering::Relaxed))
}

struct CancellableReader<'a, R> {
    inner: R,
    cancelled: &'a AtomicBool,
}

impl<'a, R> CancellableReader<'a, R> {
    const fn new(inner: R, cancelled: &'a AtomicBool) -> Self {
        Self { inner, cancelled }
    }
}

impl<R: Read> Read for CancellableReader<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::other("cancelled"));
        }
        let n = self.inner.read(buf)?;
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(io::Error::other("cancelled"));
        }
        Ok(n)
    }
}

/// Compresses `sources` into a streaming ZIP or TAR writer.
///
/// On cancellation, returns `Ok(CompressResult { files, cancelled: true })` cleanly without
/// throwing truncated-entry errors; callers are responsible for deleting any partial output file.
pub fn compress_to_writer(
    sources: &[CompressSource],
    out: &mut dyn Write,
    format: CompressFormat,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    match format {
        CompressFormat::Zip => compress_zip(sources, out, provider, cancelled, on_progress),
        CompressFormat::Tar => compress_tar(sources, out, provider, cancelled, on_progress),
        CompressFormat::SevenZ => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "7z requires a seekable local output file",
        )),
    }
}

fn compress_zip(
    sources: &[CompressSource],
    out: &mut dyn Write,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    let mut zip = ZipWriter::new_stream(out);
    let file_opts = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .unix_permissions(0o644);
    let dir_opts = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Stored)
        .unix_permissions(0o755);

    let mut files = 0usize;
    let mut aborted = false;

    for source in sources {
        if cancelled.load(Ordering::Relaxed) {
            aborted = true;
            break;
        }
        if source.is_dir {
            zip.add_directory(&source.name, dir_opts)
                .map_err(zip_err_to_io)?;
        } else {
            let path = source.path.as_deref().ok_or_else(|| {
                io::Error::new(io::ErrorKind::InvalidInput, "Missing source path")
            })?;
            let mut input = provider.open_read(path)?;
            zip.start_file(&source.name, file_opts)
                .map_err(zip_err_to_io)?;
            if !copy_cancellable(&mut *input, &mut zip, cancelled)? {
                aborted = true;
                break;
            }
            files += 1;
            on_progress(files);
        }
    }

    if !aborted && !cancelled.load(Ordering::Relaxed) {
        zip.finish().map_err(zip_err_to_io)?;
    }

    Ok(CompressResult {
        files,
        cancelled: aborted || cancelled.load(Ordering::Relaxed),
    })
}

fn compress_tar(
    sources: &[CompressSource],
    out: &mut dyn Write,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    let mut builder = tar::Builder::new(out);
    let mut files = 0usize;
    let mut aborted = false;

    for source in sources {
        if cancelled.load(Ordering::Relaxed) {
            aborted = true;
            break;
        }
        let mut header = tar::Header::new_gnu();
        if source.is_dir {
            header.set_entry_type(tar::EntryType::Directory);
            header.set_mode(0o755);
            header.set_size(0);
            header.set_cksum();
            builder.append_data(&mut header, &source.name, io::empty())?;
        } else {
            let path = source.path.as_deref().ok_or_else(|| {
                io::Error::new(io::ErrorKind::InvalidInput, "Missing source path")
            })?;
            header.set_entry_type(tar::EntryType::Regular);
            header.set_mode(0o644);
            header.set_size(source.size);
            header.set_cksum();
            let input = provider.open_read(path)?;
            let mut reader = CancellableReader::new(input, cancelled);
            match builder.append_data(&mut header, &source.name, &mut reader) {
                Ok(()) => {
                    files += 1;
                    on_progress(files);
                }
                Err(_) if cancelled.load(Ordering::Relaxed) => {
                    aborted = true;
                    break;
                }
                Err(err) => return Err(err),
            }
        }
    }

    if !aborted && !cancelled.load(Ordering::Relaxed) {
        builder.finish()?;
    }

    Ok(CompressResult {
        files,
        cancelled: aborted || cancelled.load(Ordering::Relaxed),
    })
}

/// Compresses `sources` into a seekable local `.7z` file.
/// Checks `cancelled` mid-entry and deletes any partial `out_path` on cancel or error.
pub fn compress_sevenz_local(
    sources: &[CompressSource],
    out_path: &Path,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    if cancelled.load(Ordering::Relaxed) {
        return Ok(CompressResult {
            files: 0,
            cancelled: true,
        });
    }
    if let Some(parent) = out_path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)?;
    }

    let result = compress_sevenz_inner(sources, out_path, provider, cancelled, on_progress);
    match result {
        Ok(res) if res.cancelled => {
            let _ = fs::remove_file(out_path);
            Ok(res)
        }
        Ok(res) => Ok(res),
        Err(err) => {
            let _ = fs::remove_file(out_path);
            Err(err)
        }
    }
}

fn compress_sevenz_inner(
    sources: &[CompressSource],
    out_path: &Path,
    provider: &mut dyn ArchiveSourceProvider,
    cancelled: &AtomicBool,
    on_progress: &mut dyn FnMut(usize),
) -> io::Result<CompressResult> {
    let mut writer = SevenZWriter::create(out_path).map_err(sevenz_err_to_io)?;
    let mut files = 0usize;
    let mut aborted = false;

    for source in sources {
        if cancelled.load(Ordering::Relaxed) {
            aborted = true;
            break;
        }
        if source.is_dir {
            let entry = SevenZEntry::new_directory(&source.name);
            writer
                .push_archive_entry::<io::Empty>(entry, None)
                .map_err(sevenz_err_to_io)?;
        } else {
            let path = source.path.as_deref().ok_or_else(|| {
                io::Error::new(io::ErrorKind::InvalidInput, "Missing source path")
            })?;
            let entry = SevenZEntry::new_file(&source.name);
            let input = provider.open_read(path)?;
            let reader = CancellableReader::new(input, cancelled);
            match writer.push_archive_entry(entry, Some(reader)) {
                Ok(_) => {
                    files += 1;
                    on_progress(files);
                }
                Err(_) if cancelled.load(Ordering::Relaxed) => {
                    aborted = true;
                    break;
                }
                Err(err) => return Err(sevenz_err_to_io(err)),
            }
        }
    }

    if aborted || cancelled.load(Ordering::Relaxed) {
        drop(writer);
        return Ok(CompressResult {
            files,
            cancelled: true,
        });
    }

    writer.finish()?;
    Ok(CompressResult {
        files,
        cancelled: false,
    })
}
