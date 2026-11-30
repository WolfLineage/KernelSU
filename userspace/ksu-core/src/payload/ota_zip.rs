use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::Path;

use zip::{CompressionMethod, ZipArchive};

use crate::boot_kmi;
use crate::payload::extract::Payload;
use crate::payload::reader::{RangeReadSeek, RangeReader, SliceReader};

const IO_BUF_SIZE: usize = 64 * 1024;

const BOOT_IMAGE_NAMES: &[(&str, &str)] = &[
    ("boot", "boot.img"),
    ("init_boot", "init_boot.img"),
    ("vendor_boot", "vendor_boot.img"),
];

const KERNEL_IMAGE_NAMES: &[&str] = &["boot.img"];

/// Result of probing an OTA ZIP, Factory ZIP, or raw `payload.bin`.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProbeResult {
    pub partitions: Vec<String>,
    pub kmi: Option<String>,
}

/// Filters partition names to the supported boot partitions in canonical order.
pub fn filter_boot_partitions<'a, I>(names: I) -> Vec<String>
where
    I: IntoIterator<Item = &'a str>,
{
    let present: Vec<&'a str> = names.into_iter().collect();
    BOOT_IMAGE_NAMES
        .iter()
        .filter(|&&(part, _)| present.contains(&part))
        .map(|&(part, _)| part.to_string())
        .collect()
}

/// Probes a raw `payload.bin` over any [`RangeReader`].
pub fn probe_payload<R: RangeReader + ?Sized>(
    reader: &R,
    with_kmi: bool,
    on_progress: Option<&mut dyn FnMut(&str)>,
) -> io::Result<ProbeResult> {
    let payload = Payload::open(reader)?;
    let partitions = filter_boot_partitions(payload.partition_names());
    let kmi = if with_kmi {
        payload.kernel_kmi(on_progress)
    } else {
        None
    };
    Ok(ProbeResult { partitions, kmi })
}

/// Extracts a partition from a raw `payload.bin` over any [`RangeReader`].
pub fn extract_payload<R: RangeReader + ?Sized>(
    reader: &R,
    target: &str,
    out_path: &Path,
    mut on_console: Option<&mut dyn FnMut(&str)>,
) -> io::Result<()> {
    emit(&mut on_console, "- Processing as raw payload.bin");
    Payload::open(reader)?.extract_partition(target, out_path, on_console)
}

const MAX_NESTED_ZIP_DEPTH: usize = 4;

/// Probes an OTA ZIP, Factory ZIP, or nested `image-*.zip` over any [`RangeReader`].
pub fn probe_zip<R: RangeReader + ?Sized>(
    reader: &R,
    with_kmi: bool,
    on_progress: Option<&mut dyn FnMut(&str)>,
) -> io::Result<ProbeResult> {
    probe_zip_inner(&reader, with_kmi, on_progress, 0)
}

fn probe_zip_inner(
    reader: &dyn RangeReader,
    with_kmi: bool,
    on_progress: Option<&mut dyn FnMut(&str)>,
    depth: usize,
) -> io::Result<ProbeResult> {
    if depth > MAX_NESTED_ZIP_DEPTH {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "nested image ZIP depth exceeded",
        ));
    }
    let mut zip = open_zip(reader)?;

    // 1. OTA package with STORED payload.bin
    if let Some((data_start, size)) = find_stored_entry(&mut zip, "payload.bin", "payload.bin")? {
        drop(zip);
        let slice = SliceReader::new(reader, data_start, size)?;
        return probe_payload(&slice, with_kmi, on_progress);
    }

    // 2. Direct factory boot images inside this ZIP
    let mut boot_parts = Vec::new();
    for &(part, image_name) in BOOT_IMAGE_NAMES {
        if find_entry_by_basename(&zip, image_name).is_some() {
            boot_parts.push(part.to_string());
        }
    }
    if !boot_parts.is_empty() {
        let kmi = if with_kmi {
            probe_factory_kmi(&mut zip, reader)?
        } else {
            None
        };
        return Ok(ProbeResult {
            partitions: boot_parts,
            kmi,
        });
    }

    // 3. Nested STORED image-*.zip
    if let Some(inner_idx) = find_inner_image_zip_index(&zip) {
        let (method, data_start, size) = entry_location(&mut zip, inner_idx)?;
        if method != CompressionMethod::Stored {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "image ZIP is compressed, expected STORED method",
            ));
        }
        drop(zip);
        let slice = SliceReader::new(reader, data_start, size)?;
        return probe_zip_inner(&slice, with_kmi, on_progress, depth + 1);
    }

    Err(io::Error::new(
        io::ErrorKind::NotFound,
        "boot image not found in package",
    ))
}

/// Extracts `target` (`"boot"`, `"init_boot"`, or `"vendor_boot"`) from an OTA ZIP,
/// Factory ZIP, or nested `image-*.zip` over any [`RangeReader`].
pub fn extract_from_zip<R: RangeReader + ?Sized>(
    reader: &R,
    target: &str,
    out_path: &Path,
    mut on_console: Option<&mut dyn FnMut(&str)>,
) -> io::Result<()> {
    let mut zip = open_zip(reader)?;

    // 1. OTA package
    if let Some(payload_idx) = find_exact_entry(&zip, "payload.bin") {
        emit(&mut on_console, "- Processing as OTA package");

        if let Some(meta_idx) = find_exact_entry(&zip, "META-INF/com/android/metadata")
            && let Ok(mut meta_entry) = zip.by_index(meta_idx)
        {
            let mut meta_text = String::new();
            if meta_entry.read_to_string(&mut meta_text).is_ok() {
                emit(&mut on_console, "- OTA metadata:");
                for line in meta_text.lines() {
                    if let Some(rest) = line.strip_prefix("post-") {
                        emit(&mut on_console, &format!("  {rest}"));
                    }
                }
            }
        }

        let (method, data_start, size) = entry_location(&mut zip, payload_idx)?;
        if method != CompressionMethod::Stored {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "payload.bin is compressed, expected STORED method",
            ));
        }
        drop(zip);
        let slice = SliceReader::new(reader, data_start, size)?;
        return Payload::open(&slice)?.extract_partition(target, out_path, on_console);
    }

    // 2. Factory image package
    emit(&mut on_console, "- Processing as factory image package");

    if let Some(img_idx) = find_boot_image_entry(&zip, target) {
        return extract_zip_entry(&mut zip, img_idx, reader, out_path, &mut on_console);
    }

    // 3. Nested image-*.zip
    if let Some(inner_idx) = find_inner_image_zip_index(&zip) {
        let inner_name = zip.name_for_index(inner_idx).unwrap_or("").to_string();
        emit(
            &mut on_console,
            &format!("Found inner image ZIP: {inner_name}"),
        );
        let (method, data_start, size) = entry_location(&mut zip, inner_idx)?;
        if method != CompressionMethod::Stored {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "image ZIP is compressed, expected STORED method",
            ));
        }
        drop(zip);

        let inner_slice = SliceReader::new(reader, data_start, size)?;
        let mut inner_zip = open_zip(&inner_slice)?;
        let target_idx = find_boot_image_entry(&inner_zip, target).ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                "boot image not found in inner image ZIP",
            )
        })?;
        return extract_zip_entry(
            &mut inner_zip,
            target_idx,
            &inner_slice,
            out_path,
            &mut on_console,
        );
    }

    Err(io::Error::new(
        io::ErrorKind::NotFound,
        "inner image ZIP not found in factory image package",
    ))
}

fn open_zip<R: RangeReader + ?Sized>(reader: &R) -> io::Result<ZipArchive<RangeReadSeek<'_, R>>> {
    ZipArchive::new(RangeReadSeek::new(reader)).map_err(|e| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            format!("invalid ZIP archive: {e}"),
        )
    })
}

fn find_exact_entry<R: Read + io::Seek>(zip: &ZipArchive<R>, name: &str) -> Option<usize> {
    (0..zip.len()).find(|&i| zip.name_for_index(i) == Some(name))
}

fn find_entry_by_basename<R: Read + io::Seek>(
    zip: &ZipArchive<R>,
    basename: &str,
) -> Option<usize> {
    (0..zip.len()).find(|&i| {
        zip.name_for_index(i)
            .is_some_and(|n| n.rsplit('/').next() == Some(basename))
    })
}

fn find_boot_image_entry<R: Read + io::Seek>(zip: &ZipArchive<R>, target: &str) -> Option<usize> {
    let image_name = BOOT_IMAGE_NAMES
        .iter()
        .find(|&&(k, _)| k == target)
        .map(|&(_, v)| v)?;
    find_entry_by_basename(zip, image_name)
}

fn find_inner_image_zip_index<R: Read + io::Seek>(zip: &ZipArchive<R>) -> Option<usize> {
    (0..zip.len()).find(|&i| {
        zip.name_for_index(i).is_some_and(|n| {
            let file_name = n.rsplit('/').next().unwrap_or(n);
            file_name.starts_with("image-")
                && Path::new(file_name)
                    .extension()
                    .is_some_and(|ext| ext.eq_ignore_ascii_case("zip"))
        })
    })
}

fn entry_location<R: Read + io::Seek>(
    zip: &mut ZipArchive<R>,
    index: usize,
) -> io::Result<(CompressionMethod, u64, u64)> {
    let entry = zip
        .by_index_raw(index)
        .map_err(|e| io::Error::new(io::ErrorKind::InvalidData, format!("ZIP entry error: {e}")))?;
    let data_start = entry.data_start().ok_or_else(|| {
        io::Error::new(io::ErrorKind::InvalidData, "missing ZIP entry data offset")
    })?;
    Ok((entry.compression(), data_start, entry.size()))
}

fn find_stored_entry<R: Read + io::Seek>(
    zip: &mut ZipArchive<R>,
    name: &str,
    label: &str,
) -> io::Result<Option<(u64, u64)>> {
    let Some(idx) = find_exact_entry(zip, name) else {
        return Ok(None);
    };
    let (method, data_start, size) = entry_location(zip, idx)?;
    if method != CompressionMethod::Stored {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("{label} is compressed, expected STORED method"),
        ));
    }
    Ok(Some((data_start, size)))
}

fn probe_factory_kmi<R: RangeReader + ?Sized>(
    zip: &mut ZipArchive<RangeReadSeek<'_, R>>,
    reader: &R,
) -> io::Result<Option<String>> {
    for &image_name in KERNEL_IMAGE_NAMES {
        let Some(idx) = find_entry_by_basename(zip, image_name) else {
            continue;
        };
        let (method, data_start, size) = entry_location(zip, idx)?;
        match method {
            CompressionMethod::Stored => {
                let slice = SliceReader::new(reader, data_start, size)?;
                if let Some(kmi) = boot_kmi::parse_kmi_from_reader(&slice)? {
                    return Ok(Some(kmi));
                }
            }
            CompressionMethod::Deflated => {
                let entry = zip.by_index(idx).map_err(|e| {
                    io::Error::new(io::ErrorKind::InvalidData, format!("ZIP read error: {e}"))
                })?;
                if let Some(kmi) = boot_kmi::parse_kmi_from_read(entry)? {
                    return Ok(Some(kmi));
                }
            }
            _ => {}
        }
    }
    Ok(None)
}

fn extract_zip_entry<R: RangeReader + ?Sized>(
    zip: &mut ZipArchive<RangeReadSeek<'_, R>>,
    index: usize,
    reader: &R,
    out_path: &Path,
    on_console: &mut Option<&mut dyn FnMut(&str)>,
) -> io::Result<()> {
    let name = zip.name_for_index(index).unwrap_or("").to_string();
    let (method, data_start, size) = entry_location(zip, index)?;
    emit(
        on_console,
        &format!("- Found boot image entry: {name} ({size} bytes)"),
    );
    emit(on_console, "- Downloading");

    let res = match method {
        CompressionMethod::Stored => {
            let slice = SliceReader::new(reader, data_start, size)?;
            copy_reader_to_file(&slice, out_path)
        }
        CompressionMethod::Deflated => {
            let mut entry = zip.by_index(index).map_err(|e| {
                io::Error::new(io::ErrorKind::InvalidData, format!("ZIP entry error: {e}"))
            })?;
            copy_stream_to_file(&mut entry, out_path)
        }
        other => Err(io::Error::new(
            io::ErrorKind::Unsupported,
            format!("unsupported method: {other:?}"),
        )),
    };

    if res.is_err() {
        let _ = fs::remove_file(out_path);
    }
    res
}

fn copy_reader_to_file<R: RangeReader + ?Sized>(reader: &R, out_path: &Path) -> io::Result<()> {
    let mut out = File::create(out_path)?;
    let mut buf = vec![0u8; IO_BUF_SIZE];
    let total = reader.len();
    let mut offset = 0u64;
    while offset < total {
        let chunk = usize::try_from((total - offset).min(buf.len() as u64)).unwrap_or(buf.len());
        reader.read_exact_at(offset, &mut buf[..chunk])?;
        out.write_all(&buf[..chunk])?;
        offset += chunk as u64;
    }
    out.flush()
}

fn copy_stream_to_file<R: Read>(src: &mut R, out_path: &Path) -> io::Result<()> {
    let mut out = File::create(out_path)?;
    let mut buf = vec![0u8; IO_BUF_SIZE];
    loop {
        let n = src.read(&mut buf)?;
        if n == 0 {
            break;
        }
        out.write_all(&buf[..n])?;
    }
    out.flush()
}

fn emit(cb: &mut Option<&mut dyn FnMut(&str)>, msg: &str) {
    if let Some(f) = cb.as_deref_mut() {
        f(msg);
    }
}

#[cfg(test)]
mod tests {
    use std::io::Cursor;

    use sha2::{Digest, Sha256};
    use zip::ZipWriter;
    use zip::write::SimpleFileOptions;

    use super::*;
    use crate::payload::extract::tests::build_crau_v2;
    use crate::payload::proto::{
        DeltaArchiveManifest, Extent, InstallOperation, InstallOperationType, PartitionInfo,
        PartitionUpdate,
    };

    fn make_boot_img_with_kmi(banner: &[u8]) -> Vec<u8> {
        let mut img = vec![0u8; 8192];
        img[0..8].copy_from_slice(b"ANDROID!");
        img[8..12].copy_from_slice(&4096u32.to_le_bytes());
        img[40..44].copy_from_slice(&4u32.to_le_bytes());
        img[4096..4096 + banner.len()].copy_from_slice(banner);
        img
    }

    #[test]
    fn ota_zip_stored_payload_and_metadata() {
        let boot_img = make_boot_img_with_kmi(b"Linux version 6.6.89-android15-11-g1234567\0");
        let hash = Sha256::digest(&boot_img).to_vec();
        let manifest = DeltaArchiveManifest {
            block_size: Some(4096),
            partitions: vec![
                PartitionUpdate {
                    partition_name: "system".to_string(),
                    ..Default::default()
                },
                PartitionUpdate {
                    partition_name: "boot".to_string(),
                    new_partition_info: Some(PartitionInfo {
                        size: Some(boot_img.len() as u64),
                        hash: Some(hash),
                    }),
                    operations: vec![InstallOperation {
                        r#type: InstallOperationType::Replace as i32,
                        data_offset: Some(0),
                        data_length: Some(boot_img.len() as u64),
                        dst_extents: vec![Extent {
                            start_block: Some(0),
                            num_blocks: Some(2),
                        }],
                        ..Default::default()
                    }],
                    ..Default::default()
                },
            ],
            ..Default::default()
        };
        let payload_bin = build_crau_v2(&manifest, &boot_img);

        let mut zip_buf = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut zip_buf);
            let stored = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            zw.start_file("payload.bin", stored).unwrap();
            zw.write_all(&payload_bin).unwrap();

            let deflated =
                SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
            zw.start_file("META-INF/com/android/metadata", deflated)
                .unwrap();
            zw.write_all(
                b"ota-type=AB\npost-build=test/dev:15\npost-security-patch-level=2026-01-01\n",
            )
            .unwrap();
            zw.finish().unwrap();
        }
        let zip_bytes = zip_buf.into_inner();

        let probe = probe_zip(&zip_bytes, true, None).unwrap();
        assert_eq!(probe.partitions, vec!["boot"]);
        assert_eq!(probe.kmi.as_deref(), Some("android15-6.6"));

        let dir = tempfile::tempdir().unwrap();
        let out_path = dir.path().join("boot.img");
        let mut logs = Vec::new();
        let mut cb = |s: &str| logs.push(s.to_string());
        extract_from_zip(&zip_bytes, "boot", &out_path, Some(&mut cb)).unwrap();

        assert_eq!(fs::read(&out_path).unwrap(), boot_img);
        assert!(logs.iter().any(|l| l == "  build=test/dev:15"));
        assert!(
            logs.iter()
                .any(|l| l == "  security-patch-level=2026-01-01")
        );
    }

    #[test]
    fn factory_zip_deflated_boot_image() {
        let boot_img = make_boot_img_with_kmi(b"Linux version 6.1.75-android14-11-gabcdef\0");

        let mut zip_buf = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut zip_buf);
            let deflated =
                SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
            zw.start_file("factory/boot.img", deflated).unwrap();
            zw.write_all(&boot_img).unwrap();
            zw.finish().unwrap();
        }
        let zip_bytes = zip_buf.into_inner();

        let probe = probe_zip(&zip_bytes, true, None).unwrap();
        assert_eq!(probe.partitions, vec!["boot"]);
        assert_eq!(probe.kmi.as_deref(), Some("android14-6.1"));

        let dir = tempfile::tempdir().unwrap();
        let out_path = dir.path().join("boot.img");
        extract_from_zip(&zip_bytes, "boot", &out_path, None).unwrap();
        assert_eq!(fs::read(&out_path).unwrap(), boot_img);
    }

    #[test]
    fn nested_stored_image_zip() {
        let boot_img = make_boot_img_with_kmi(b"Linux version 5.15.148-android13-8-g111111\0");
        let init_boot_img = vec![0x5Au8; 4096];

        let mut inner_buf = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut inner_buf);
            let deflated =
                SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
            zw.start_file("boot.img", deflated).unwrap();
            zw.write_all(&boot_img).unwrap();

            let stored = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            zw.start_file("init_boot.img", stored).unwrap();
            zw.write_all(&init_boot_img).unwrap();
            zw.finish().unwrap();
        }
        let inner_bytes = inner_buf.into_inner();

        let mut outer_buf = Cursor::new(Vec::new());
        {
            let mut zw = ZipWriter::new(&mut outer_buf);
            let stored = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
            zw.start_file("device-factory/image-device-1234.zip", stored)
                .unwrap();
            zw.write_all(&inner_bytes).unwrap();
            zw.finish().unwrap();
        }
        let outer_bytes = outer_buf.into_inner();

        let probe = probe_zip(&outer_bytes, true, None).unwrap();
        assert_eq!(probe.partitions, vec!["boot", "init_boot"]);
        assert_eq!(probe.kmi.as_deref(), Some("android13-5.15"));

        let dir = tempfile::tempdir().unwrap();
        let out_init = dir.path().join("init_boot.img");
        extract_from_zip(&outer_bytes, "init_boot", &out_init, None).unwrap();
        assert_eq!(fs::read(&out_init).unwrap(), init_boot_img);
    }
}
