use std::borrow::Cow;
use std::fs::{self, File};
use std::io::{self, BufRead, BufReader, Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use bzip2::read::MultiBzDecoder;
use flate2::bufread::DeflateDecoder;
use flate2::read::MultiGzDecoder;
use lzma_rust2::XzReader;
use sevenz_rust2::{Archive as SevenZArchive, ArchiveReader as SevenZReader, Password};
use tar::Archive as TarArchive;
use zip::ZipArchive;
use zip::result::ZipError;

use super::format::{
    ArchiveKind, archive_kind, is_single_compressed, sanitize_entry, single_entry_name,
};
use super::{
    ArchiveItem, ArchiveSink, COPY_BUFFER_SIZE, DEFAULT_PREVIEW_MAX_BYTES, ExtractResult,
    RAR_UNSUPPORTED_MSG,
};

const SEVENZ_CANCELLED_SENTINEL: &str = "cancelled";
const SEVENZ_FOUND_SENTINEL: &str = "found";

fn zip_err_to_io(err: ZipError) -> io::Error {
    match err {
        ZipError::Io(io_err) => io_err,
        ZipError::FileNotFound => io::Error::new(io::ErrorKind::NotFound, "ZIP entry not found"),
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

fn sevenz_err_to_io(err: sevenz_rust2::Error) -> io::Error {
    match err {
        sevenz_rust2::Error::Io(io_err, _) | sevenz_rust2::Error::FileOpen(io_err, _) => io_err,
        sevenz_rust2::Error::FileNotFound => {
            io::Error::new(io::ErrorKind::NotFound, "7z entry not found")
        }
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

fn format_tar_name(raw: &str, is_dir: bool) -> String {
    if is_dir && !raw.ends_with('/') {
        format!("{raw}/")
    } else {
        raw.to_string()
    }
}

fn wrap_decompressor<'a>(
    kind: ArchiveKind,
    raw: Box<dyn Read + 'a>,
) -> io::Result<Box<dyn Read + 'a>> {
    let buffered = BufReader::with_capacity(COPY_BUFFER_SIZE, raw);
    match kind {
        ArchiveKind::Gzip => Ok(Box::new(MultiGzDecoder::new(buffered))),
        ArchiveKind::Bzip2 => Ok(Box::new(MultiBzDecoder::new(buffered))),
        ArchiveKind::Xz => Ok(Box::new(XzReader::new(buffered, false))),
        ArchiveKind::Tar => Ok(Box::new(buffered)),
        ArchiveKind::Zip | ArchiveKind::SevenZ | ArchiveKind::Rar => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "not a stream-compressed format",
        )),
    }
}

fn copy_bounded(reader: &mut dyn Read, writer: &mut dyn Write, max_bytes: usize) -> io::Result<()> {
    let mut buf = vec![0u8; COPY_BUFFER_SIZE];
    let mut remaining = max_bytes;
    while remaining > 0 {
        let want = buf.len().min(remaining);
        let n = reader.read(&mut buf[..want])?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n])?;
        remaining -= n;
    }
    Ok(())
}

fn list_tar_stream<R: Read>(reader: R, limit: usize) -> io::Result<Vec<ArchiveItem>> {
    let mut archive = TarArchive::new(reader);
    let mut items = Vec::new();
    for entry_res in archive.entries()? {
        if items.len() >= limit {
            break;
        }
        let entry = entry_res?;
        let is_dir = entry.header().entry_type().is_dir();
        let raw_name = entry.path()?.to_string_lossy().into_owned();
        let name = format_tar_name(&raw_name, is_dir);
        let size = entry.size() as i64;
        items.push(ArchiveItem { name, size, is_dir });
    }
    Ok(items)
}

fn extract_tar_entry<R: Read>(
    reader: R,
    entry_name: &str,
    out_path: &Path,
    max_bytes: usize,
) -> io::Result<()> {
    let mut archive = TarArchive::new(reader);
    for entry_res in archive.entries()? {
        let mut entry = entry_res?;
        let is_dir = entry.header().entry_type().is_dir();
        let raw_name = entry.path()?.to_string_lossy().into_owned();
        if !is_dir && raw_name == entry_name {
            let mut out = File::create(out_path)?;
            copy_bounded(&mut entry, &mut out, max_bytes)?;
            return Ok(());
        }
    }
    Err(io::Error::new(
        io::ErrorKind::NotFound,
        format!("归档中找不到条目：{entry_name}"),
    ))
}

fn extract_tar_stream<R: Read>(
    reader: R,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
) -> io::Result<ExtractResult> {
    let mut archive = TarArchive::new(reader);
    let mut files = 0usize;
    let mut skipped = 0usize;
    for entry_res in archive.entries()? {
        if cancelled.load(Ordering::Relaxed) {
            break;
        }
        let mut entry = entry_res?;
        let entry_type = entry.header().entry_type();
        let raw_name = entry.path()?.to_string_lossy().into_owned();
        let Some(safe) = sanitize_entry(&raw_name) else {
            skipped += 1;
            continue;
        };
        if entry_type.is_dir() {
            sink.mkdirs(&safe)?;
        } else if entry_type.is_file() {
            if sink.write_file(&safe, &mut entry, cancelled)? {
                files += 1;
            } else {
                let _ = sink.delete_file(&safe);
                break;
            }
        } else {
            skipped += 1;
        }
    }
    Ok(ExtractResult { files, skipped })
}

/// Lists archive entries from a local file up to `limit`.
pub fn list_local(
    local_path: &Path,
    path_hint: &str,
    limit: usize,
) -> io::Result<Vec<ArchiveItem>> {
    let kind = archive_kind(path_hint);
    if kind == Some(ArchiveKind::Rar) {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            RAR_UNSUPPORTED_MSG,
        ));
    }
    if limit == 0 {
        return Ok(Vec::new());
    }
    if is_single_compressed(path_hint) {
        return Ok(vec![ArchiveItem {
            name: single_entry_name(path_hint),
            size: -1,
            is_dir: false,
        }]);
    }
    match kind {
        Some(ArchiveKind::Zip) => {
            let file = File::open(local_path)?;
            let mut zip = ZipArchive::new(file).map_err(zip_err_to_io)?;
            let count = zip.len().min(limit);
            let mut items = Vec::with_capacity(count);
            for i in 0..count {
                let entry = zip.by_index_raw(i).map_err(zip_err_to_io)?;
                items.push(ArchiveItem {
                    name: entry.name().to_string(),
                    size: entry.size() as i64,
                    is_dir: entry.is_dir(),
                });
            }
            Ok(items)
        }
        Some(ArchiveKind::SevenZ) => {
            let archive = SevenZArchive::open(local_path).map_err(sevenz_err_to_io)?;
            let items = archive
                .files
                .iter()
                .take(limit)
                .map(|entry| ArchiveItem {
                    name: entry.name.clone(),
                    size: entry.size as i64,
                    is_dir: entry.is_directory,
                })
                .collect();
            Ok(items)
        }
        Some(k @ (ArchiveKind::Tar | ArchiveKind::Gzip | ArchiveKind::Bzip2 | ArchiveKind::Xz)) => {
            let file = File::open(local_path)?;
            let stream = wrap_decompressor(k, Box::new(file))?;
            list_tar_stream(stream, limit)
        }
        Some(ArchiveKind::Rar) => unreachable!(),
        None => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("不支持的归档格式：{path_hint}"),
        )),
    }
}

/// Extracts a single named entry from a local archive file into `out_path` (bounded to 32 MiB).
pub fn extract_entry_local(
    local_path: &Path,
    path_hint: &str,
    entry_name: &str,
    out_path: &Path,
) -> io::Result<()> {
    extract_entry_local_bounded(
        local_path,
        path_hint,
        entry_name,
        out_path,
        DEFAULT_PREVIEW_MAX_BYTES,
    )
}

/// Extracts a single named entry from a local archive file into `out_path`, capped at `max_bytes`.
pub fn extract_entry_local_bounded(
    local_path: &Path,
    path_hint: &str,
    entry_name: &str,
    out_path: &Path,
    max_bytes: usize,
) -> io::Result<()> {
    let kind = archive_kind(path_hint);
    if kind == Some(ArchiveKind::Rar) {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            RAR_UNSUPPORTED_MSG,
        ));
    }
    if let Some(parent) = out_path.parent()
        && !parent.as_os_str().is_empty()
    {
        fs::create_dir_all(parent)?;
    }
    if is_single_compressed(path_hint) {
        let Some(k) = kind else {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                format!("不支持的归档格式：{path_hint}"),
            ));
        };
        let file = File::open(local_path)?;
        let mut stream = wrap_decompressor(k, Box::new(file))?;
        let mut out = File::create(out_path)?;
        return copy_bounded(&mut stream, &mut out, max_bytes);
    }
    match kind {
        Some(ArchiveKind::Zip) => {
            let file = File::open(local_path)?;
            let mut zip = ZipArchive::new(file).map_err(zip_err_to_io)?;
            let mut entry = zip.by_name(entry_name).map_err(|err| match err {
                ZipError::FileNotFound => io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("归档中找不到条目：{entry_name}"),
                ),
                other => zip_err_to_io(other),
            })?;
            if entry.is_dir() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("条目是目录：{entry_name}"),
                ));
            }
            let mut out = File::create(out_path)?;
            copy_bounded(&mut entry, &mut out, max_bytes)
        }
        Some(ArchiveKind::SevenZ) => {
            let mut reader =
                SevenZReader::open(local_path, Password::empty()).map_err(sevenz_err_to_io)?;
            let mut found = false;
            let res = reader.for_each_entries(|entry, entry_reader| {
                if !entry.is_directory && entry.name == entry_name {
                    let mut out = File::create(out_path).map_err(sevenz_rust2::Error::from)?;
                    copy_bounded(entry_reader, &mut out, max_bytes)
                        .map_err(sevenz_rust2::Error::from)?;
                    found = true;
                    return Err(sevenz_rust2::Error::Other(Cow::Borrowed(
                        SEVENZ_FOUND_SENTINEL,
                    )));
                }
                Ok(true)
            });
            if found {
                return Ok(());
            }
            match res {
                Ok(()) => Err(io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("归档中找不到条目：{entry_name}"),
                )),
                Err(sevenz_rust2::Error::Other(msg)) if msg == SEVENZ_FOUND_SENTINEL => Ok(()),
                Err(err) => Err(sevenz_err_to_io(err)),
            }
        }
        Some(k @ (ArchiveKind::Tar | ArchiveKind::Gzip | ArchiveKind::Bzip2 | ArchiveKind::Xz)) => {
            let file = File::open(local_path)?;
            let stream = wrap_decompressor(k, Box::new(file))?;
            extract_tar_entry(stream, entry_name, out_path, max_bytes)
        }
        Some(ArchiveKind::Rar) => unreachable!(),
        None => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("不支持的归档格式：{path_hint}"),
        )),
    }
}

const ZIP_LOCAL_FILE_HEADER_SIG: u32 = 0x0403_4b50;
const ZIP_CENTRAL_DIR_SIG: u32 = 0x0201_4b50;
const ZIP_EOCD_SIG: u32 = 0x0605_4b50;
const ZIP_ZIP64_EOCD_SIG: u32 = 0x0606_4b50;
const ZIP_DATA_DESC_SIG: u32 = 0x0807_4b50;
const ZIP_FLAG_DATA_DESCRIPTOR: u16 = 0x0008;
const ZIP_METHOD_STORED: u16 = 0;
const ZIP_METHOD_DEFLATED: u16 = 8;

fn parse_zip64_comp_size(extra: &[u8]) -> Option<u64> {
    let mut pos = 0usize;
    while pos + 4 <= extra.len() {
        let header_id = u16::from_le_bytes([extra[pos], extra[pos + 1]]);
        let data_size = usize::from(u16::from_le_bytes([extra[pos + 2], extra[pos + 3]]));
        pos += 4;
        if pos + data_size > extra.len() {
            break;
        }
        if header_id == 0x0001 && data_size >= 16 {
            // In ZIP64 extra field: uncompressed size (8 bytes), compressed size (8 bytes).
            let comp = u64::from_le_bytes(extra[pos + 8..pos + 16].try_into().ok()?);
            return Some(comp);
        }
        pos += data_size;
    }
    None
}

const fn is_next_zip_signature(bytes: &[u8]) -> bool {
    if bytes.len() < 4 {
        return false;
    }
    let sig = u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
    matches!(
        sig,
        ZIP_LOCAL_FILE_HEADER_SIG | ZIP_CENTRAL_DIR_SIG | ZIP_EOCD_SIG | ZIP_ZIP64_EOCD_SIG
    )
}

fn consume_zip_data_descriptor<R: Read>(
    buffered: &mut BufReader<R>,
    zip64: bool,
) -> io::Result<()> {
    let mut first4 = [0u8; 4];
    buffered.read_exact(&mut first4)?;
    let sig = u32::from_le_bytes(first4);
    let base_remaining = if sig == ZIP_DATA_DESC_SIG { 12 } else { 8 };
    let mut rest = [0u8; 12];
    buffered.read_exact(&mut rest[..base_remaining])?;

    // Check if the stream uses a 64-bit data descriptor (8 extra bytes for 64-bit sizes).
    let next = buffered.fill_buf()?;
    if zip64 || (!next.is_empty() && !is_next_zip_signature(next)) {
        let mut extra8 = [0u8; 8];
        buffered.read_exact(&mut extra8)?;
    }
    Ok(())
}

struct ZipEntryMeta {
    method: u16,
    has_dd: bool,
    comp_size: u64,
}

fn write_or_drain_zip_entry(
    safe: Option<&str>,
    reader: &mut dyn Read,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
    result: &mut ExtractResult,
) -> io::Result<bool> {
    if let Some(rel) = safe {
        let written = sink.write_file(rel, reader, cancelled)?;
        if written {
            result.files += 1;
        } else {
            let _ = sink.delete_file(rel);
        }
        Ok(written)
    } else {
        io::copy(reader, &mut io::sink())?;
        result.skipped += 1;
        Ok(true)
    }
}

fn extract_zip_stream_entry<R: Read>(
    buffered: &mut BufReader<R>,
    meta: &ZipEntryMeta,
    safe: Option<&str>,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
    result: &mut ExtractResult,
) -> io::Result<bool> {
    match meta.method {
        ZIP_METHOD_STORED => {
            if meta.has_dd && meta.comp_size == 0 {
                write_or_drain_zip_entry(safe, &mut io::empty(), sink, cancelled, result)
            } else {
                let mut limited = buffered.by_ref().take(meta.comp_size);
                write_or_drain_zip_entry(safe, &mut limited, sink, cancelled, result)
            }
        }
        ZIP_METHOD_DEFLATED => {
            if meta.has_dd {
                let mut decoder = DeflateDecoder::new(buffered);
                write_or_drain_zip_entry(safe, &mut decoder, sink, cancelled, result)
            } else {
                let limited = buffered.by_ref().take(meta.comp_size);
                let mut decoder = flate2::read::DeflateDecoder::new(limited);
                write_or_drain_zip_entry(safe, &mut decoder, sink, cancelled, result)
            }
        }
        other => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("unsupported streaming ZIP compression method: {other}"),
        )),
    }
}

fn extract_zip_stream<R: Read>(
    reader: R,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
) -> io::Result<ExtractResult> {
    let mut buffered = BufReader::with_capacity(COPY_BUFFER_SIZE, reader);
    let mut result = ExtractResult::default();

    while !cancelled.load(Ordering::Relaxed) {
        let mut sig_buf = [0u8; 4];
        match buffered.read_exact(&mut sig_buf) {
            Ok(()) => {}
            Err(err) if err.kind() == io::ErrorKind::UnexpectedEof => break,
            Err(err) => return Err(err),
        }
        let sig = u32::from_le_bytes(sig_buf);
        if matches!(sig, ZIP_CENTRAL_DIR_SIG | ZIP_EOCD_SIG | ZIP_ZIP64_EOCD_SIG) {
            break;
        }
        if sig != ZIP_LOCAL_FILE_HEADER_SIG {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("invalid ZIP local header signature: 0x{sig:08x}"),
            ));
        }

        let mut hdr = [0u8; 26];
        buffered.read_exact(&mut hdr)?;
        let version_needed = u16::from_le_bytes([hdr[0], hdr[1]]);
        let flags = u16::from_le_bytes([hdr[2], hdr[3]]);
        let method = u16::from_le_bytes([hdr[4], hdr[5]]);
        let comp_size32 = u32::from_le_bytes([hdr[14], hdr[15], hdr[16], hdr[17]]);
        let name_len = usize::from(u16::from_le_bytes([hdr[22], hdr[23]]));
        let extra_len = usize::from(u16::from_le_bytes([hdr[24], hdr[25]]));

        let mut name_bytes = vec![0u8; name_len];
        buffered.read_exact(&mut name_bytes)?;
        let raw_name = String::from_utf8_lossy(&name_bytes).into_owned();

        let mut extra = vec![0u8; extra_len];
        if extra_len > 0 {
            buffered.read_exact(&mut extra)?;
        }

        let has_dd = (flags & ZIP_FLAG_DATA_DESCRIPTOR) != 0;
        let has_zip64 = version_needed >= 45 || comp_size32 == u32::MAX;
        let comp_size = if comp_size32 == u32::MAX {
            parse_zip64_comp_size(&extra).unwrap_or_else(|| u64::from(comp_size32))
        } else {
            u64::from(comp_size32)
        };

        let is_dir = raw_name.ends_with('/');
        let safe = sanitize_entry(&raw_name);

        if is_dir {
            if comp_size > 0 {
                io::copy(&mut buffered.by_ref().take(comp_size), &mut io::sink())?;
            }
            if has_dd {
                let next = buffered.fill_buf()?;
                if !is_next_zip_signature(next) {
                    consume_zip_data_descriptor(&mut buffered, has_zip64)?;
                }
            }
            if let Some(dir) = safe {
                sink.mkdirs(&dir)?;
            } else {
                result.skipped += 1;
            }
            continue;
        }

        let meta = ZipEntryMeta {
            method,
            has_dd,
            comp_size,
        };
        if !extract_zip_stream_entry(
            &mut buffered,
            &meta,
            safe.as_deref(),
            sink,
            cancelled,
            &mut result,
        )? {
            break;
        }
        if has_dd {
            consume_zip_data_descriptor(&mut buffered, has_zip64)?;
        }
    }

    Ok(result)
}

/// Extracts a streaming archive (ZIP, TAR, TAR.{GZ,BZ2,XZ}, single .{gz,gzip,bz2,xz}) into `sink`.
pub fn extract_from_read(
    reader: Box<dyn Read>,
    path_hint: &str,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
) -> io::Result<ExtractResult> {
    let kind = archive_kind(path_hint);
    if kind == Some(ArchiveKind::Rar) {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            RAR_UNSUPPORTED_MSG,
        ));
    }
    if kind == Some(ArchiveKind::SevenZ) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "7z archive requires local file extraction",
        ));
    }
    sink.mkdirs("")?;
    if is_single_compressed(path_hint) {
        let Some(k) = kind else {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                format!("不支持的归档格式：{path_hint}"),
            ));
        };
        let safe = sanitize_entry(&single_entry_name(path_hint))
            .unwrap_or_else(|| "entry.bin".to_string());
        let mut decompressed = wrap_decompressor(k, reader)?;
        let written = sink.write_file(&safe, &mut decompressed, cancelled)?;
        if !written {
            let _ = sink.delete_file(&safe);
        }
        return Ok(ExtractResult {
            files: usize::from(written),
            skipped: 0,
        });
    }
    match kind {
        Some(ArchiveKind::Zip) => extract_zip_stream(reader, sink, cancelled),
        Some(k @ (ArchiveKind::Tar | ArchiveKind::Gzip | ArchiveKind::Bzip2 | ArchiveKind::Xz)) => {
            let stream = wrap_decompressor(k, reader)?;
            extract_tar_stream(stream, sink, cancelled)
        }
        Some(ArchiveKind::SevenZ | ArchiveKind::Rar) => unreachable!(),
        None => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("不支持的归档格式：{path_hint}"),
        )),
    }
}

/// Extracts a local seekable `.7z` archive into `sink`, checking `cancelled` mid-entry.
pub fn extract_sevenz_local(
    local_path: &Path,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
) -> io::Result<ExtractResult> {
    sink.mkdirs("")?;
    let mut reader = SevenZReader::open(local_path, Password::empty()).map_err(sevenz_err_to_io)?;
    let mut files = 0usize;
    let mut skipped = 0usize;
    let res = reader.for_each_entries(|entry, entry_reader| {
        if cancelled.load(Ordering::Relaxed) {
            return Err(sevenz_rust2::Error::Other(Cow::Borrowed(
                SEVENZ_CANCELLED_SENTINEL,
            )));
        }
        let Some(safe) = sanitize_entry(&entry.name) else {
            skipped += 1;
            return Ok(true);
        };
        if entry.is_directory {
            sink.mkdirs(&safe).map_err(sevenz_rust2::Error::from)?;
        } else {
            let written = sink
                .write_file(&safe, entry_reader, cancelled)
                .map_err(sevenz_rust2::Error::from)?;
            if written {
                files += 1;
            } else {
                let _ = sink.delete_file(&safe);
                return Err(sevenz_rust2::Error::Other(Cow::Borrowed(
                    SEVENZ_CANCELLED_SENTINEL,
                )));
            }
        }
        Ok(true)
    });
    match res {
        Ok(()) => Ok(ExtractResult { files, skipped }),
        Err(sevenz_rust2::Error::Other(msg)) if msg == SEVENZ_CANCELLED_SENTINEL => {
            Ok(ExtractResult { files, skipped })
        }
        Err(_) if cancelled.load(Ordering::Relaxed) => Ok(ExtractResult { files, skipped }),
        Err(err) => Err(sevenz_err_to_io(err)),
    }
}

/// Fast-path extraction for local/app-readable archive files across all supported formats.
pub fn extract_local(
    local_path: &Path,
    path_hint: &str,
    sink: &mut dyn ArchiveSink,
    cancelled: &AtomicBool,
) -> io::Result<ExtractResult> {
    match archive_kind(path_hint) {
        Some(ArchiveKind::Rar) => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            RAR_UNSUPPORTED_MSG,
        )),
        Some(ArchiveKind::SevenZ) => extract_sevenz_local(local_path, sink, cancelled),
        Some(ArchiveKind::Zip) => {
            sink.mkdirs("")?;
            let file = File::open(local_path)?;
            let mut zip = ZipArchive::new(file).map_err(zip_err_to_io)?;
            let mut files = 0usize;
            let mut skipped = 0usize;
            for i in 0..zip.len() {
                if cancelled.load(Ordering::Relaxed) {
                    break;
                }
                let mut entry = zip.by_index(i).map_err(zip_err_to_io)?;
                let Some(safe) = sanitize_entry(entry.name()) else {
                    skipped += 1;
                    continue;
                };
                if entry.is_dir() {
                    sink.mkdirs(&safe)?;
                } else if sink.write_file(&safe, &mut entry, cancelled)? {
                    files += 1;
                } else {
                    let _ = sink.delete_file(&safe);
                    break;
                }
            }
            Ok(ExtractResult { files, skipped })
        }
        Some(ArchiveKind::Tar | ArchiveKind::Gzip | ArchiveKind::Bzip2 | ArchiveKind::Xz) => {
            let file = File::open(local_path)?;
            extract_from_read(Box::new(file), path_hint, sink, cancelled)
        }
        None => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("不支持的归档格式：{path_hint}"),
        )),
    }
}
