use std::io::{self, Read};
use std::path::Path;
use std::sync::OnceLock;

use flate2::read::GzDecoder;
use lzma_rust2::XzReader;
use regex_lite::Regex;

use crate::payload::reader::{FileRangeReader, RangeReader};

const BOOT_MAGIC: &[u8] = b"ANDROID!";
const HEADER_READ_SIZE: usize = 64;
const INITIAL_KERNEL_PROBE: usize = 1 << 20;
const INITIAL_REMOTE_PROBE: usize = 256 * 1024;
const REMOTE_PROBE_GROWTH: u64 = 4;
const KMI_SCAN_OVERLAP: usize = 64;
const DEFAULT_DECOMPRESS_LIMIT: usize = 24 * 1024 * 1024;

const GZIP_MAGIC: &[u8] = &[0x1F, 0x8B];
const XZ_MAGIC: &[u8] = &[0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00];
const LZ4_FRAME_MAGIC: &[u8] = &[0x04, 0x22, 0x4D, 0x18];

fn kmi_regex() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        Regex::new(r"(\d+\.\d+)(?:\S+)?(android\d+)").expect("valid static KMI regex")
    })
}

const fn header_total_size(version: u32) -> Option<u64> {
    match version {
        0 => Some(1632),
        1 => Some(1648),
        2 => Some(1660),
        3 => Some(1580),
        4 => Some(1584),
        _ => None,
    }
}

fn u32_le(data: &[u8], offset: usize) -> Option<u32> {
    let bytes: [u8; 4] = data.get(offset..offset + 4)?.try_into().ok()?;
    Some(u32::from_le_bytes(bytes))
}

const fn align_up(value: u64, alignment: u64) -> Option<u64> {
    if alignment == 0 {
        return None;
    }
    let Some(sum) = value.checked_add(alignment - 1) else {
        return None;
    };
    Some((sum / alignment) * alignment)
}

/// Parses an Android boot image header (v0-v4) and returns `(kernel_offset, kernel_size)`.
pub fn boot_kernel_block(header: &[u8]) -> Option<(usize, usize)> {
    if header.len() < HEADER_READ_SIZE || !header.starts_with(BOOT_MAGIC) {
        return None;
    }
    let kernel_size = u64::from(u32_le(header, 8)?);
    let header_version = u32_le(header, 40)?;
    if kernel_size == 0 {
        return None;
    }
    let header_total = header_total_size(header_version)?;
    let page_size = if header_version >= 3 {
        4096
    } else {
        u64::from(u32_le(header, 36)?)
    };
    if page_size == 0 {
        return None;
    }
    let kernel_offset = align_up(header_total, page_size)?;
    Some((
        usize::try_from(kernel_offset).ok()?,
        usize::try_from(kernel_size).ok()?,
    ))
}

fn scan_kmi_range(bytes: &[u8], from: usize, to: usize) -> Option<String> {
    let end = to.min(bytes.len());
    if end < 4 || from >= end - 3 {
        return None;
    }
    let re = kmi_regex();
    for i in from..(end - 3) {
        let b0 = bytes[i];
        let b1 = bytes[i + 1];
        let b2 = bytes[i + 2];
        let b3 = bytes[i + 3];
        if b1 != b'.' || !b2.is_ascii_digit() {
            continue;
        }
        if (b0 != b'5' || !b3.is_ascii_digit()) && !(b'6'..=b'9').contains(&b0) {
            continue;
        }
        let window_end = bytes.len().min(i + 100);
        let nul = bytes[i..window_end]
            .iter()
            .position(|&b| b == 0)
            .map_or(window_end, |p| i + p);
        let text = String::from_utf8_lossy(&bytes[i..nul]);
        if let Some(caps) = re.captures(&text) {
            let ver = caps.get(1)?.as_str();
            let android = caps.get(2)?.as_str();
            return Some(format!("{android}-{ver}"));
        }
    }
    None
}

/// Scans arbitrary kernel bytes for an Android GKI KMI banner (e.g. `"android15-6.6"`).
pub fn scan_kmi(bytes: &[u8]) -> Option<String> {
    scan_kmi_range(bytes, 0, bytes.len())
}

fn is_compressed_kernel(data: &[u8]) -> bool {
    data.starts_with(GZIP_MAGIC) || data.starts_with(XZ_MAGIC) || data.starts_with(LZ4_FRAME_MAGIC)
}

fn read_prefix_tolerant<R: Read>(mut reader: R, limit: usize) -> Option<Vec<u8>> {
    if limit == 0 {
        return None;
    }
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    while out.len() < limit {
        let max_read = buf.len().min(limit - out.len());
        match reader.read(&mut buf[..max_read]) {
            Ok(0) | Err(_) => break,
            Ok(n) => out.extend_from_slice(&buf[..n]),
        }
    }
    if out.is_empty() { None } else { Some(out) }
}

/// Decompresses up to `limit` bytes from a gzip, xz, or lz4-frame kernel prefix.
/// Truncated streams gracefully return whatever bytes were decoded before the error.
pub fn decompress_kernel_prefix(data: &[u8], limit: usize) -> Option<Vec<u8>> {
    if limit == 0 {
        return None;
    }
    if data.starts_with(GZIP_MAGIC) {
        read_prefix_tolerant(GzDecoder::new(data), limit)
    } else if data.starts_with(XZ_MAGIC) {
        read_prefix_tolerant(XzReader::new(data, false), limit)
    } else if data.starts_with(LZ4_FRAME_MAGIC) {
        let decoder = lz4::Decoder::new(data).ok()?;
        read_prefix_tolerant(decoder, limit)
    } else {
        None
    }
}

/// Parses KMI from a boot image prefix starting at offset 0.
/// `from_prefix_offset` skips already-scanned bytes with an overlap window.
pub fn parse_kmi_from_boot_data(data: &[u8], from_prefix_offset: usize) -> Option<String> {
    let (kernel_offset, kernel_size) = boot_kernel_block(data)?;
    if data.len() <= kernel_offset.saturating_add(4) {
        return None;
    }
    let kernel_end = data.len().min(kernel_offset.saturating_add(kernel_size));
    if kernel_end <= kernel_offset {
        return None;
    }

    let scan_from = kernel_offset.max(from_prefix_offset.saturating_sub(KMI_SCAN_OVERLAP));
    if scan_from < kernel_end
        && let Some(kmi) = scan_kmi_range(data, scan_from, kernel_end)
    {
        return Some(kmi);
    }

    let kernel_slice = &data[kernel_offset..kernel_end];
    if is_compressed_kernel(kernel_slice)
        && let Some(decompressed) = decompress_kernel_prefix(kernel_slice, DEFAULT_DECOMPRESS_LIMIT)
        && let Some(kmi) = scan_kmi(&decompressed)
    {
        return Some(kmi);
    }
    None
}

/// Extracts KMI from a local boot image file, reading only the header and kernel block.
pub fn parse_kmi_from_boot_file(path: &Path) -> io::Result<Option<String>> {
    let reader = FileRangeReader::open(path)?;
    let header = reader.read_range(0, HEADER_READ_SIZE)?;
    let Some((kernel_offset, kernel_size)) = boot_kernel_block(&header) else {
        return Ok(None);
    };

    let mut probe_size = INITIAL_KERNEL_PROBE.min(kernel_size);
    loop {
        let data = reader.read_range(kernel_offset as u64, probe_size)?;
        if data.is_empty() {
            return Ok(None);
        }
        if let Some(kmi) = scan_kmi(&data) {
            return Ok(Some(kmi));
        }
        if is_compressed_kernel(&data)
            && let Some(decompressed) = decompress_kernel_prefix(&data, DEFAULT_DECOMPRESS_LIMIT)
            && let Some(kmi) = scan_kmi(&decompressed)
        {
            return Ok(Some(kmi));
        }
        if probe_size >= kernel_size || data.len() < probe_size {
            return Ok(None);
        }
        probe_size = probe_size.saturating_mul(4).min(kernel_size);
    }
}

/// Extracts KMI from a random-access [`RangeReader`] with exponentially growing prefix probes.
pub fn parse_kmi_from_reader(reader: &dyn RangeReader) -> io::Result<Option<String>> {
    let max_size = reader.len();
    if max_size == 0 {
        return Ok(None);
    }
    let mut probe_size = (INITIAL_REMOTE_PROBE as u64).min(max_size);
    loop {
        let len = usize::try_from(probe_size).unwrap_or(usize::MAX);
        let data = reader.read_range(0, len)?;
        if data.is_empty() {
            return Ok(None);
        }
        if let Some(kmi) = parse_kmi_from_boot_data(&data, 0) {
            return Ok(Some(kmi));
        }
        if probe_size >= max_size {
            return Ok(None);
        }
        probe_size = probe_size.saturating_mul(REMOTE_PROBE_GROWTH).min(max_size);
    }
}

/// Extracts KMI from a sequential [`Read`] stream (such as a DEFLATED ZIP entry).
pub fn parse_kmi_from_read<R: Read>(mut reader: R) -> io::Result<Option<String>> {
    let mut header = [0u8; HEADER_READ_SIZE];
    if read_some_exact(&mut reader, &mut header)? < HEADER_READ_SIZE {
        return Ok(None);
    }
    let Some((kernel_offset, kernel_size)) = boot_kernel_block(&header) else {
        return Ok(None);
    };
    if kernel_offset < HEADER_READ_SIZE {
        return Ok(None);
    }
    let mut to_skip = (kernel_offset - HEADER_READ_SIZE) as u64;
    let mut sink = [0u8; 4096];
    while to_skip > 0 {
        let want = usize::try_from(to_skip.min(sink.len() as u64)).unwrap_or(sink.len());
        let n = reader.read(&mut sink[..want])?;
        if n == 0 {
            return Ok(None);
        }
        to_skip -= n as u64;
    }

    let mut data = Vec::new();
    let mut target_size = INITIAL_KERNEL_PROBE.min(kernel_size);
    loop {
        let prev_len = data.len();
        data.resize(target_size, 0);
        let read_n = read_some_exact(&mut reader, &mut data[prev_len..target_size])?;
        data.truncate(prev_len + read_n);
        if data.is_empty() {
            return Ok(None);
        }
        if let Some(kmi) = scan_kmi(&data) {
            return Ok(Some(kmi));
        }
        if is_compressed_kernel(&data)
            && let Some(decompressed) = decompress_kernel_prefix(&data, DEFAULT_DECOMPRESS_LIMIT)
            && let Some(kmi) = scan_kmi(&decompressed)
        {
            return Ok(Some(kmi));
        }
        if data.len() >= kernel_size || read_n < (target_size - prev_len) {
            return Ok(None);
        }
        target_size = target_size.saturating_mul(4).min(kernel_size);
    }
}

fn read_some_exact<R: Read>(reader: &mut R, buf: &mut [u8]) -> io::Result<usize> {
    let mut total = 0;
    while total < buf.len() {
        let n = reader.read(&mut buf[total..])?;
        if n == 0 {
            break;
        }
        total += n;
    }
    Ok(total)
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use flate2::Compression;
    use flate2::write::GzEncoder;
    use lzma_rust2::{XzOptions, XzWriter};

    use super::*;

    fn make_boot_header(version: u32, page_size: u32, kernel_size: u32) -> Vec<u8> {
        let mut hdr = vec![0u8; 64];
        hdr[0..8].copy_from_slice(BOOT_MAGIC);
        hdr[8..12].copy_from_slice(&kernel_size.to_le_bytes());
        hdr[36..40].copy_from_slice(&page_size.to_le_bytes());
        hdr[40..44].copy_from_slice(&version.to_le_bytes());
        hdr
    }

    fn make_boot_image(version: u32, page_size: u32, kernel: &[u8]) -> Vec<u8> {
        let hdr = make_boot_header(version, page_size, kernel.len() as u32);
        let (kernel_offset, _) = boot_kernel_block(&hdr).expect("valid header");
        let mut img = vec![0u8; kernel_offset + kernel.len()];
        img[..64].copy_from_slice(&hdr);
        img[kernel_offset..].copy_from_slice(kernel);
        img
    }

    #[test]
    fn boot_header_versions_v0_to_v4() {
        assert_eq!(
            boot_kernel_block(&make_boot_header(0, 2048, 1234)),
            Some((2048, 1234))
        );
        assert_eq!(
            boot_kernel_block(&make_boot_header(1, 2048, 4096)),
            Some((2048, 4096))
        );
        assert_eq!(
            boot_kernel_block(&make_boot_header(2, 4096, 8192)),
            Some((4096, 8192))
        );
        // v3 and v4 ignore header[36..40] and always use 4096
        assert_eq!(
            boot_kernel_block(&make_boot_header(3, 0, 16384)),
            Some((4096, 16384))
        );
        assert_eq!(
            boot_kernel_block(&make_boot_header(4, 0, 32768)),
            Some((4096, 32768))
        );
        // Invalid cases
        assert_eq!(boot_kernel_block(&make_boot_header(5, 4096, 100)), None);
        assert_eq!(boot_kernel_block(&make_boot_header(0, 0, 100)), None);
        assert_eq!(boot_kernel_block(&make_boot_header(4, 4096, 0)), None);
        assert_eq!(boot_kernel_block(&[0u8; 64]), None);
    }

    #[test]
    fn scan_kmi_formats_and_filters() {
        let banner = b"Linux version 6.6.89-android15-11-g1234567890 (build@host)\0";
        assert_eq!(scan_kmi(banner).as_deref(), Some("android15-6.6"));

        let banner_515 = b"\0\0Linux version 5.15.148-android13-8-00001-gabcdef\0";
        assert_eq!(scan_kmi(banner_515).as_deref(), Some("android13-5.15"));

        assert_eq!(scan_kmi(b"no kernel banner here"), None);
    }

    #[test]
    fn parse_kmi_raw_and_straddling_overlap_boundary() {
        let mut kernel = vec![0u8; 2048];
        let banner = b"Linux version 6.1.75-android14-11-gdeadbeef\0";
        // Place banner right across offset 4096 + 1020..1064
        let rel = 1020;
        kernel[rel..rel + banner.len()].copy_from_slice(banner);
        let img = make_boot_image(4, 4096, &kernel);

        // First scan up to 4096 + 1030 misses the full banner (truncated before "android14")
        assert_eq!(parse_kmi_from_boot_data(&img[..4096 + 1030], 0), None);
        // Second scan starting from previous offset 4096 + 1030 catches it via KMI_SCAN_OVERLAP
        assert_eq!(
            parse_kmi_from_boot_data(&img, 4096 + 1030).as_deref(),
            Some("android14-6.1")
        );
    }

    #[test]
    fn parse_kmi_compressed_gzip_xz_lz4_and_truncated() {
        let mut raw_kernel = vec![b'A'; 4096];
        let banner = b"\0Linux version 6.6.30-android15-8-g11223344\0";
        raw_kernel[512..512 + banner.len()].copy_from_slice(banner);

        // Gzip
        let mut gz_buf = Vec::new();
        {
            let mut enc = GzEncoder::new(&mut gz_buf, Compression::default());
            enc.write_all(&raw_kernel).unwrap();
            enc.finish().unwrap();
        }
        let img_gz = make_boot_image(4, 4096, &gz_buf);
        assert_eq!(
            parse_kmi_from_boot_data(&img_gz, 0).as_deref(),
            Some("android15-6.6")
        );
        // Truncated gzip prefix still decodes prefix
        let truncated_gz = &gz_buf[..gz_buf.len() - 4];
        let dec_gz = decompress_kernel_prefix(truncated_gz, 65536).unwrap();
        assert_eq!(scan_kmi(&dec_gz).as_deref(), Some("android15-6.6"));

        // XZ
        let mut xz_buf = Vec::new();
        {
            let mut enc = XzWriter::new(&mut xz_buf, XzOptions::with_preset(1)).unwrap();
            enc.write_all(&raw_kernel).unwrap();
            enc.finish().unwrap();
        }
        let xz_boot_img = make_boot_image(4, 4096, &xz_buf);
        assert_eq!(
            parse_kmi_from_boot_data(&xz_boot_img, 0).as_deref(),
            Some("android15-6.6")
        );

        // LZ4 frame
        let mut lz4_buf = Vec::new();
        {
            let mut enc = lz4::EncoderBuilder::new().build(&mut lz4_buf).unwrap();
            enc.write_all(&raw_kernel).unwrap();
            let (_w, res) = enc.finish();
            res.unwrap();
        }
        let img_lz4 = make_boot_image(4, 4096, &lz4_buf);
        assert_eq!(
            parse_kmi_from_boot_data(&img_lz4, 0).as_deref(),
            Some("android15-6.6")
        );
    }

    #[test]
    fn parse_kmi_from_boot_file_and_reader() {
        let mut kernel = vec![0u8; 8192];
        let banner = b"Linux version 6.12.1-android16-0-g99887766\0";
        kernel[100..100 + banner.len()].copy_from_slice(banner);
        let img = make_boot_image(4, 4096, &kernel);

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("boot.img");
        std::fs::write(&path, &img).unwrap();

        assert_eq!(
            parse_kmi_from_boot_file(&path).unwrap().as_deref(),
            Some("android16-6.12")
        );
        assert_eq!(
            parse_kmi_from_reader(&img).unwrap().as_deref(),
            Some("android16-6.12")
        );
        assert_eq!(
            parse_kmi_from_read(img.as_slice()).unwrap().as_deref(),
            Some("android16-6.12")
        );
    }
}
