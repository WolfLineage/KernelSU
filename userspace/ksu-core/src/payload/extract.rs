use std::fmt::Write as _;
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufReader, Read, Seek, SeekFrom, Write};
use std::path::Path;

use bzip2::read::BzDecoder;
use lzma_rust2::XzReader;
use prost::Message;
use sha2::{Digest, Sha256};

use crate::boot_kmi;
use crate::payload::proto::{
    DeltaArchiveManifest, Extent, InstallOperation, InstallOperationType, PartitionUpdate,
};
use crate::payload::reader::{RangeReader, RangeSliceRead};

const PAYLOAD_MAGIC: &[u8; 4] = b"CrAU";
const PAYLOAD_HEADER_LEN: usize = 24;
const MAX_MANIFEST_LEN: u64 = 256 * 1024 * 1024;
const IO_BUF_SIZE: usize = 64 * 1024;

const BOOT_PARTITION_NAMES: &[&str] = &["boot", "vendor_kernel_boot"];
const KMI_PROBE_LIMIT: usize = 24 * 1024 * 1024;
const HEADER_PROBE_LIMIT: usize = 64 * 1024;

/// Parsed Android A/B OTA `payload.bin` (`CrAU` v2) over any [`RangeReader`].
pub struct Payload<'a, R: RangeReader + ?Sized> {
    reader: &'a R,
    manifest: DeltaArchiveManifest,
    data_base: u64,
}

impl<'a, R: RangeReader + ?Sized> Payload<'a, R> {
    /// Reads and validates the `CrAU` v2 header and decodes `DeltaArchiveManifest`.
    pub fn open(reader: &'a R) -> io::Result<Self> {
        let mut hdr = [0u8; PAYLOAD_HEADER_LEN];
        reader.read_exact_at(0, &mut hdr)?;

        if &hdr[0..4] != PAYLOAD_MAGIC {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Invalid payload: invalid magic",
            ));
        }

        let version = u64::from_be_bytes(hdr[4..12].try_into().expect("8 bytes"));
        if version != 2 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Invalid payload: unsupported version: {version}"),
            ));
        }

        let manifest_len = u64::from_be_bytes(hdr[12..20].try_into().expect("8 bytes"));
        if manifest_len == 0 || manifest_len > MAX_MANIFEST_LEN {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Invalid payload: invalid manifest length: {manifest_len}"),
            ));
        }

        let manifest_sig_len = u32::from_be_bytes(hdr[20..24].try_into().expect("4 bytes"));
        let data_base = (PAYLOAD_HEADER_LEN as u64)
            .checked_add(manifest_len)
            .and_then(|v| v.checked_add(u64::from(manifest_sig_len)))
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "Invalid payload: offset overflow",
                )
            })?;

        if data_base > reader.len() {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "Invalid payload: truncated header/manifest",
            ));
        }

        let manifest_len_usize = usize::try_from(manifest_len).map_err(|_| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                "manifest length exceeds address space",
            )
        })?;
        let mut manifest_buf = vec![0u8; manifest_len_usize];
        reader.read_exact_at(PAYLOAD_HEADER_LEN as u64, &mut manifest_buf)?;

        let manifest = DeltaArchiveManifest::decode(manifest_buf.as_slice()).map_err(|e| {
            io::Error::new(
                io::ErrorKind::InvalidData,
                format!("Invalid payload manifest: {e}"),
            )
        })?;

        Ok(Self {
            reader,
            manifest,
            data_base,
        })
    }

    pub const fn manifest(&self) -> &DeltaArchiveManifest {
        &self.manifest
    }

    pub fn partition_names(&self) -> Vec<&str> {
        self.manifest
            .partitions
            .iter()
            .map(|p| p.partition_name.as_str())
            .collect()
    }

    /// Extracts the kernel KMI from `boot` or `vendor_kernel_boot` with minimal range reads.
    /// Probes the middle operation first (for EFI PE GKI kernels), then falls back to a
    /// sequential prefix walk.
    pub fn kernel_kmi(&self, mut on_progress: Option<&mut dyn FnMut(&str)>) -> Option<String> {
        for &name in BOOT_PARTITION_NAMES {
            let Some(partition) = self
                .manifest
                .partitions
                .iter()
                .find(|p| p.partition_name == name)
            else {
                continue;
            };
            if let Some(kmi) = self.probe_kernel_middle(partition, &mut on_progress) {
                return Some(kmi);
            }
            if let Some(kmi) = self.walk_kernel_prefix(partition, &mut on_progress) {
                return Some(kmi);
            }
        }
        None
    }

    /// Extracts `partition_name` to `out_path` using streaming decompression, multi-extent
    /// scatter writes, and streaming SHA-256 verification. Deletes `out_path` on any error
    /// or hash mismatch.
    pub fn extract_partition(
        &self,
        partition_name: &str,
        out_path: &Path,
        mut on_console: Option<&mut dyn FnMut(&str)>,
    ) -> io::Result<()> {
        let partition = self
            .manifest
            .partitions
            .iter()
            .find(|p| p.partition_name == partition_name)
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::NotFound,
                    format!("partition {partition_name} not found in payload"),
                )
            })?;

        emit(
            &mut on_console,
            &format!("- Found partition {}", partition.partition_name),
        );

        let res = self.extract_partition_inner(partition, out_path, &mut on_console);
        if res.is_err() {
            let _ = fs::remove_file(out_path);
        }
        res
    }

    fn extract_partition_inner(
        &self,
        partition: &PartitionUpdate,
        out_path: &Path,
        on_console: &mut Option<&mut dyn FnMut(&str)>,
    ) -> io::Result<()> {
        let block_size = self.manifest.block_size_u64();
        if block_size == 0 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Invalid payload: block_size is zero",
            ));
        }

        let partition_size = partition
            .new_partition_info
            .as_ref()
            .and_then(|info| info.size)
            .unwrap_or(0);

        let mut out_file = OpenOptions::new()
            .create(true)
            .write(true)
            .read(true)
            .truncate(true)
            .open(out_path)?;
        out_file.set_len(partition_size)?;

        let count = partition.operations.len();
        for (index, op) in partition.operations.iter().enumerate() {
            if index % 5 == 0 || index + 1 == count {
                emit(on_console, &format!("- Downloading {}/{count}", index + 1));
            }
            self.process_operation(&mut out_file, op, block_size, partition_size)?;
        }

        out_file.flush()?;

        let expected_hash = partition
            .new_partition_info
            .as_ref()
            .and_then(|info| info.hash.as_deref())
            .filter(|h| !h.is_empty());

        let Some(expected_hash) = expected_hash else {
            emit(on_console, "Hash verification skipped");
            return Ok(());
        };

        let actual_hash = sha256_file(&mut out_file)?;
        if actual_hash.as_slice() != expected_hash {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "Hash mismatch, expected {}, but got {}",
                    to_hex(expected_hash),
                    to_hex(&actual_hash)
                ),
            ));
        }
        emit(on_console, "Hash verification passed");
        Ok(())
    }

    fn process_operation(
        &self,
        out_file: &mut File,
        op: &InstallOperation,
        block_size: u64,
        partition_size: u64,
    ) -> io::Result<()> {
        let op_type = op.op_type().ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::Unsupported,
                format!("Unsupported operation type: {}", op.r#type),
            )
        })?;

        match op_type {
            InstallOperationType::Zero | InstallOperationType::Discard => {
                zero_extents(out_file, &op.dst_extents, block_size, partition_size)
            }
            InstallOperationType::Replace
            | InstallOperationType::ReplaceBz
            | InstallOperationType::ReplaceXz
            | InstallOperationType::ReplaceZstd => {
                let data_offset = op.data_offset.unwrap_or(0);
                let data_len = op.data_length.unwrap_or(0);
                let abs_offset = self.data_base.checked_add(data_offset).ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "operation data offset overflow")
                })?;
                let abs_end = abs_offset.checked_add(data_len).ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "operation data length overflow")
                })?;
                if abs_end > self.reader.len() {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "operation blob extends past payload end",
                    ));
                }

                let slice_read = BufReader::with_capacity(
                    IO_BUF_SIZE,
                    RangeSliceRead::new(self.reader, abs_offset, data_len),
                );
                let mut writer =
                    ExtentWriter::new(out_file, &op.dst_extents, block_size, partition_size);

                match op_type {
                    InstallOperationType::Replace => stream_copy(slice_read, &mut writer)?,
                    InstallOperationType::ReplaceBz => {
                        stream_copy(BzDecoder::new(slice_read), &mut writer)?;
                    }
                    InstallOperationType::ReplaceXz => {
                        stream_copy(XzReader::new(slice_read, false), &mut writer)?;
                    }
                    InstallOperationType::ReplaceZstd => {
                        let decoder = zstd::stream::read::Decoder::new(slice_read)?;
                        stream_copy(decoder, &mut writer)?;
                    }
                    _ => unreachable!(),
                }
                Ok(())
            }
            other => Err(io::Error::new(
                io::ErrorKind::Unsupported,
                format!("Unsupported operation type: {other:?}"),
            )),
        }
    }

    fn op_ranges(&self, partition: &PartitionUpdate) -> Vec<(u64, u64)> {
        let block_size = self.manifest.block_size_u64();
        let mut offset = 0u64;
        partition
            .operations
            .iter()
            .map(|op| {
                let blocks: u64 = op
                    .dst_extents
                    .iter()
                    .map(|e| e.num_blocks.unwrap_or(0))
                    .sum();
                let size = blocks.saturating_mul(block_size);
                let range = (offset, offset.saturating_add(size));
                offset = range.1;
                range
            })
            .collect()
    }

    fn probe_kernel_middle(
        &self,
        partition: &PartitionUpdate,
        on_progress: &mut Option<&mut dyn FnMut(&str)>,
    ) -> Option<String> {
        let ranges = self.op_ranges(partition);
        let first_idx = ranges.iter().position(|&(start, _)| start == 0)?;
        let first = &partition.operations[first_idx];
        let first_type = first.op_type()?;
        if !is_kmi_op_type(first_type) || first.data_length.unwrap_or(0) == 0 {
            return None;
        }

        let header_read = usize::try_from(
            first
                .data_length
                .unwrap_or(0)
                .min(HEADER_PROBE_LIMIT as u64),
        )
        .ok()?;
        let header_raw = self
            .reader
            .read_range(
                self.data_base.checked_add(first.data_offset.unwrap_or(0))?,
                header_read,
            )
            .ok()?;
        let header_chunk = decode_kmi_chunk(&header_raw, first_type)?;
        let (kernel_offset, kernel_size) = boot_kmi::boot_kernel_block(&header_chunk)?;
        if kernel_size == 0 {
            return None;
        }

        let target = (kernel_offset as u64).saturating_add((kernel_size / 2) as u64);
        let middle_idx = ranges
            .iter()
            .position(|&(start, end)| start <= target && target < end)?;
        let count = partition.operations.len();

        for idx in (middle_idx.saturating_sub(1)..=middle_idx).rev() {
            let op = &partition.operations[idx];
            let Some(op_type) = op.op_type() else {
                continue;
            };
            let data_len = op.data_length.unwrap_or(0);
            if data_len == 0 || !is_kmi_op_type(op_type) {
                continue;
            }
            emit(
                on_progress,
                &format!("- Analyzing boot partition {}/{count}", idx + 1),
            );
            let read_len = usize::try_from(data_len.min(KMI_PROBE_LIMIT as u64)).ok()?;
            let raw = self
                .reader
                .read_range(
                    self.data_base.checked_add(op.data_offset.unwrap_or(0))?,
                    read_len,
                )
                .ok()?;
            let Some(chunk) = decode_kmi_chunk(&raw, op_type) else {
                continue;
            };
            if let Some(kmi) = boot_kmi::scan_kmi(&chunk) {
                return Some(kmi);
            }
        }
        None
    }

    fn walk_kernel_prefix(
        &self,
        partition: &PartitionUpdate,
        on_progress: &mut Option<&mut dyn FnMut(&str)>,
    ) -> Option<String> {
        let mut prefix = Vec::new();
        let mut scanned_prefix = 0usize;
        let count = partition.operations.len();

        for (index, op) in partition.operations.iter().enumerate() {
            if index % 5 == 0 || index + 1 == count {
                emit(
                    on_progress,
                    &format!("- Analyzing boot partition {}/{count}", index + 1),
                );
            }
            let data_len = op.data_length.unwrap_or(0);
            if data_len == 0 || op.dst_extents.is_empty() {
                continue;
            }
            let Some(op_type) = op.op_type() else {
                continue;
            };
            if !is_kmi_op_type(op_type) {
                continue;
            }

            let read_len = usize::try_from(data_len.min(KMI_PROBE_LIMIT as u64)).ok()?;
            let raw = self
                .reader
                .read_range(
                    self.data_base.checked_add(op.data_offset.unwrap_or(0))?,
                    read_len,
                )
                .ok()?;
            let chunk = decode_kmi_chunk(&raw, op_type)?;
            prefix.extend_from_slice(&chunk);
            if let Some(kmi) = boot_kmi::parse_kmi_from_boot_data(&prefix, scanned_prefix) {
                return Some(kmi);
            }
            scanned_prefix = prefix.len();
            if prefix.len() >= KMI_PROBE_LIMIT {
                return None;
            }
        }
        None
    }
}

const fn is_kmi_op_type(op_type: InstallOperationType) -> bool {
    matches!(
        op_type,
        InstallOperationType::Replace
            | InstallOperationType::ReplaceBz
            | InstallOperationType::ReplaceXz
            | InstallOperationType::ReplaceZstd
    )
}

fn decode_kmi_chunk(data: &[u8], op_type: InstallOperationType) -> Option<Vec<u8>> {
    match op_type {
        InstallOperationType::Replace => Some(data.to_vec()),
        InstallOperationType::ReplaceBz => read_prefix_tolerant(BzDecoder::new(data)),
        InstallOperationType::ReplaceXz => read_prefix_tolerant(XzReader::new(data, false)),
        InstallOperationType::ReplaceZstd => {
            let dec = zstd::stream::read::Decoder::new(data).ok()?;
            read_prefix_tolerant(dec)
        }
        _ => None,
    }
}

fn read_prefix_tolerant<R: Read>(mut reader: R) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    while out.len() < KMI_PROBE_LIMIT {
        let max_read = buf.len().min(KMI_PROBE_LIMIT - out.len());
        match reader.read(&mut buf[..max_read]) {
            Ok(0) | Err(_) => break,
            Ok(n) => out.extend_from_slice(&buf[..n]),
        }
    }
    if out.is_empty() { None } else { Some(out) }
}

fn emit(cb: &mut Option<&mut dyn FnMut(&str)>, msg: &str) {
    if let Some(f) = cb.as_deref_mut() {
        f(msg);
    }
}

fn stream_copy<R: Read, W: Write>(mut src: R, dst: &mut W) -> io::Result<()> {
    let mut buf = vec![0u8; IO_BUF_SIZE];
    loop {
        let n = src.read(&mut buf)?;
        if n == 0 {
            break;
        }
        dst.write_all(&buf[..n])?;
    }
    Ok(())
}

fn zero_extents(
    out_file: &mut File,
    extents: &[Extent],
    block_size: u64,
    partition_size: u64,
) -> io::Result<()> {
    static ZEROS: [u8; IO_BUF_SIZE] = [0u8; IO_BUF_SIZE];
    for ext in extents {
        let start = ext
            .start_block
            .unwrap_or(0)
            .checked_mul(block_size)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "extent offset overflow"))?;
        if start >= partition_size {
            continue;
        }
        let len = ext
            .num_blocks
            .unwrap_or(0)
            .checked_mul(block_size)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "extent length overflow"))?;
        let mut remaining = len.min(partition_size - start);
        out_file.seek(SeekFrom::Start(start))?;
        while remaining > 0 {
            let chunk = usize::try_from(remaining.min(ZEROS.len() as u64)).unwrap_or(ZEROS.len());
            out_file.write_all(&ZEROS[..chunk])?;
            remaining -= chunk as u64;
        }
    }
    Ok(())
}

/// Scatter writer that distributes a contiguous byte stream across `dst_extents`.
struct ExtentWriter<'a> {
    file: &'a mut File,
    extents: &'a [Extent],
    block_size: u64,
    partition_size: u64,
    extent_idx: usize,
    offset_in_extent: u64,
    needs_seek: bool,
}

impl<'a> ExtentWriter<'a> {
    const fn new(
        file: &'a mut File,
        extents: &'a [Extent],
        block_size: u64,
        partition_size: u64,
    ) -> Self {
        Self {
            file,
            extents,
            block_size,
            partition_size,
            extent_idx: 0,
            offset_in_extent: 0,
            needs_seek: true,
        }
    }
}

impl Write for ExtentWriter<'_> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        let mut written_total = 0usize;
        while written_total < buf.len() {
            let Some(ext) = self.extents.get(self.extent_idx) else {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "operation output exceeds dst_extents capacity",
                ));
            };
            let ext_len = ext
                .num_blocks
                .unwrap_or(0)
                .checked_mul(self.block_size)
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "extent length overflow")
                })?;
            if self.offset_in_extent >= ext_len {
                self.extent_idx += 1;
                self.offset_in_extent = 0;
                self.needs_seek = true;
                continue;
            }
            let ext_start = ext
                .start_block
                .unwrap_or(0)
                .checked_mul(self.block_size)
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "extent offset overflow")
                })?;
            let file_pos = ext_start
                .checked_add(self.offset_in_extent)
                .ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "extent position overflow")
                })?;

            let avail_in_ext = ext_len - self.offset_in_extent;
            let to_consume =
                usize::try_from(((buf.len() - written_total) as u64).min(avail_in_ext))
                    .unwrap_or(buf.len() - written_total);

            if file_pos < self.partition_size {
                let to_write =
                    usize::try_from((to_consume as u64).min(self.partition_size - file_pos))
                        .unwrap_or(to_consume);
                if self.needs_seek {
                    self.file.seek(SeekFrom::Start(file_pos))?;
                    self.needs_seek = false;
                }
                self.file
                    .write_all(&buf[written_total..written_total + to_write])?;
            }

            written_total += to_consume;
            self.offset_in_extent += to_consume as u64;
            if self.offset_in_extent == ext_len {
                self.extent_idx += 1;
                self.offset_in_extent = 0;
                self.needs_seek = true;
            }
        }
        Ok(written_total)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.file.flush()
    }
}

fn sha256_file(file: &mut File) -> io::Result<[u8; 32]> {
    file.seek(SeekFrom::Start(0))?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; IO_BUF_SIZE];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize().into())
}

fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let _ = write!(&mut s, "{b:02x}");
    }
    s
}

#[cfg(test)]
pub(crate) mod tests {
    use std::io::Write;

    use bzip2::Compression as BzCompression;
    use bzip2::write::BzEncoder;
    use lzma_rust2::{XzOptions, XzWriter};

    use super::*;
    use crate::payload::proto::PartitionInfo;

    pub fn build_crau_v2(manifest: &DeltaArchiveManifest, blobs: &[u8]) -> Vec<u8> {
        let manifest_bytes = manifest.encode_to_vec();
        let sig = b"SIG!";
        let mut out = Vec::new();
        out.extend_from_slice(PAYLOAD_MAGIC);
        out.extend_from_slice(&2u64.to_be_bytes());
        out.extend_from_slice(&(manifest_bytes.len() as u64).to_be_bytes());
        out.extend_from_slice(&(sig.len() as u32).to_be_bytes());
        out.extend_from_slice(&manifest_bytes);
        out.extend_from_slice(sig);
        out.extend_from_slice(blobs);
        out
    }

    fn compress_bz2(data: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut enc = BzEncoder::new(&mut out, BzCompression::fast());
        enc.write_all(data).unwrap();
        enc.finish().unwrap();
        out
    }

    fn compress_xz(data: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut enc = XzWriter::new(&mut out, XzOptions::with_preset(1)).unwrap();
        enc.write_all(data).unwrap();
        enc.finish().unwrap();
        out
    }

    fn compress_zstd(data: &[u8]) -> Vec<u8> {
        zstd::stream::encode_all(data, 1).unwrap()
    }

    #[test]
    #[allow(clippy::too_many_lines)]
    fn extract_all_op_types_multi_extent_and_sha256_pass() {
        let block_size = 4096usize;
        // 6 blocks total:
        // block 0: REPLACE
        // block 1: REPLACE_BZ
        // block 2: REPLACE_XZ
        // block 3: ZERO
        // blocks 5 then 4 (out-of-order multi-extent): REPLACE_ZSTD
        let mut expected = vec![0u8; 6 * block_size];
        expected[0..block_size].fill(0x11);
        expected[block_size..2 * block_size].fill(0x22);
        expected[2 * block_size..3 * block_size].fill(0x33);
        expected[3 * block_size..4 * block_size].fill(0x00);
        expected[4 * block_size..5 * block_size].fill(0x55);
        expected[5 * block_size..6 * block_size].fill(0x44);

        let mut blobs = Vec::new();
        let mut ops = Vec::new();

        // Op 0: REPLACE -> block 0
        let off0 = blobs.len() as u64;
        blobs.extend_from_slice(&expected[0..block_size]);
        ops.push(InstallOperation {
            r#type: InstallOperationType::Replace as i32,
            data_offset: Some(off0),
            data_length: Some(block_size as u64),
            dst_extents: vec![Extent {
                start_block: Some(0),
                num_blocks: Some(1),
            }],
            ..Default::default()
        });

        // Op 1: REPLACE_BZ -> block 1
        let bz = compress_bz2(&expected[block_size..2 * block_size]);
        let off1 = blobs.len() as u64;
        blobs.extend_from_slice(&bz);
        ops.push(InstallOperation {
            r#type: InstallOperationType::ReplaceBz as i32,
            data_offset: Some(off1),
            data_length: Some(bz.len() as u64),
            dst_extents: vec![Extent {
                start_block: Some(1),
                num_blocks: Some(1),
            }],
            ..Default::default()
        });

        // Op 2: REPLACE_XZ -> block 2
        let xz = compress_xz(&expected[2 * block_size..3 * block_size]);
        let off2 = blobs.len() as u64;
        blobs.extend_from_slice(&xz);
        ops.push(InstallOperation {
            r#type: InstallOperationType::ReplaceXz as i32,
            data_offset: Some(off2),
            data_length: Some(xz.len() as u64),
            dst_extents: vec![Extent {
                start_block: Some(2),
                num_blocks: Some(1),
            }],
            ..Default::default()
        });

        // Op 3: ZERO -> block 3
        ops.push(InstallOperation {
            r#type: InstallOperationType::Zero as i32,
            dst_extents: vec![Extent {
                start_block: Some(3),
                num_blocks: Some(1),
            }],
            ..Default::default()
        });

        // Op 4: REPLACE_ZSTD -> multi-extent scatter write: first block 5 (0x44), then block 4 (0x55)
        let mut zstd_plain = vec![0x44u8; block_size];
        zstd_plain.extend_from_slice(&vec![0x55u8; block_size]);
        let zst = compress_zstd(&zstd_plain);
        let off4 = blobs.len() as u64;
        blobs.extend_from_slice(&zst);
        ops.push(InstallOperation {
            r#type: InstallOperationType::ReplaceZstd as i32,
            data_offset: Some(off4),
            data_length: Some(zst.len() as u64),
            dst_extents: vec![
                Extent {
                    start_block: Some(5),
                    num_blocks: Some(1),
                },
                Extent {
                    start_block: Some(4),
                    num_blocks: Some(1),
                },
            ],
            ..Default::default()
        });

        let hash: Vec<u8> = Sha256::digest(&expected).to_vec();
        let manifest = DeltaArchiveManifest {
            block_size: Some(block_size as u32),
            partitions: vec![PartitionUpdate {
                partition_name: "boot".to_string(),
                new_partition_info: Some(PartitionInfo {
                    size: Some(expected.len() as u64),
                    hash: Some(hash),
                }),
                operations: ops,
                ..Default::default()
            }],
            ..Default::default()
        };

        let raw_payload = build_crau_v2(&manifest, &blobs);
        let payload = Payload::open(&raw_payload).unwrap();
        assert_eq!(payload.partition_names(), vec!["boot"]);

        let dir = tempfile::tempdir().unwrap();
        let out_path = dir.path().join("boot.img");
        let mut logs = Vec::new();
        let mut log_fn = |s: &str| logs.push(s.to_string());
        payload
            .extract_partition("boot", &out_path, Some(&mut log_fn))
            .unwrap();

        let actual = fs::read(&out_path).unwrap();
        assert_eq!(actual, expected);
        assert!(logs.iter().any(|l| l.contains("Hash verification passed")));
    }

    #[test]
    fn extract_sha256_mismatch_deletes_output_file() {
        let block_size = 4096usize;
        let data = vec![0xABu8; block_size];
        let manifest = DeltaArchiveManifest {
            block_size: Some(block_size as u32),
            partitions: vec![PartitionUpdate {
                partition_name: "init_boot".to_string(),
                new_partition_info: Some(PartitionInfo {
                    size: Some(block_size as u64),
                    hash: Some(vec![0u8; 32]),
                }),
                operations: vec![InstallOperation {
                    r#type: InstallOperationType::Replace as i32,
                    data_offset: Some(0),
                    data_length: Some(block_size as u64),
                    dst_extents: vec![Extent {
                        start_block: Some(0),
                        num_blocks: Some(1),
                    }],
                    ..Default::default()
                }],
                ..Default::default()
            }],
            ..Default::default()
        };

        let raw_payload = build_crau_v2(&manifest, &data);
        let payload = Payload::open(&raw_payload).unwrap();

        let dir = tempfile::tempdir().unwrap();
        let out_path = dir.path().join("init_boot.img");
        let err = payload
            .extract_partition("init_boot", &out_path, None)
            .unwrap_err();
        assert!(err.to_string().contains("Hash mismatch"));
        assert!(!out_path.exists(), "incomplete output file must be deleted");
    }

    #[test]
    fn middle_op_kmi_probing() {
        let block_size = 4096usize;
        // Build a 4-block boot image:
        // block 0: Android boot v4 header with kernel_size = 3 * 4096
        // block 1: empty kernel prefix
        // block 2: middle of kernel (~50%) containing KMI banner (ZSTD compressed!)
        // block 3: trailing kernel bytes
        let mut hdr_block = vec![0u8; block_size];
        hdr_block[0..8].copy_from_slice(b"ANDROID!");
        hdr_block[8..12].copy_from_slice(&((3 * block_size) as u32).to_le_bytes());
        hdr_block[40..44].copy_from_slice(&4u32.to_le_bytes());

        let blk1 = vec![0u8; block_size];
        let mut blk2 = vec![0u8; block_size];
        let banner = b"Linux version 6.6.89-android15-11-gabcdef12\0";
        blk2[200..200 + banner.len()].copy_from_slice(banner);
        let blk2_zst = compress_zstd(&blk2);
        let blk3 = vec![0u8; block_size];

        let mut blobs = Vec::new();
        let off0 = 0u64;
        blobs.extend_from_slice(&hdr_block);
        let off1 = blobs.len() as u64;
        blobs.extend_from_slice(&blk1);
        let off2 = blobs.len() as u64;
        blobs.extend_from_slice(&blk2_zst);
        let off3 = blobs.len() as u64;
        blobs.extend_from_slice(&blk3);

        let manifest = DeltaArchiveManifest {
            block_size: Some(block_size as u32),
            partitions: vec![PartitionUpdate {
                partition_name: "boot".to_string(),
                new_partition_info: Some(PartitionInfo {
                    size: Some((4 * block_size) as u64),
                    hash: None,
                }),
                operations: vec![
                    InstallOperation {
                        r#type: InstallOperationType::Replace as i32,
                        data_offset: Some(off0),
                        data_length: Some(hdr_block.len() as u64),
                        dst_extents: vec![Extent {
                            start_block: Some(0),
                            num_blocks: Some(1),
                        }],
                        ..Default::default()
                    },
                    InstallOperation {
                        r#type: InstallOperationType::Replace as i32,
                        data_offset: Some(off1),
                        data_length: Some(blk1.len() as u64),
                        dst_extents: vec![Extent {
                            start_block: Some(1),
                            num_blocks: Some(1),
                        }],
                        ..Default::default()
                    },
                    InstallOperation {
                        r#type: InstallOperationType::ReplaceZstd as i32,
                        data_offset: Some(off2),
                        data_length: Some(blk2_zst.len() as u64),
                        dst_extents: vec![Extent {
                            start_block: Some(2),
                            num_blocks: Some(1),
                        }],
                        ..Default::default()
                    },
                    InstallOperation {
                        r#type: InstallOperationType::Replace as i32,
                        data_offset: Some(off3),
                        data_length: Some(blk3.len() as u64),
                        dst_extents: vec![Extent {
                            start_block: Some(3),
                            num_blocks: Some(1),
                        }],
                        ..Default::default()
                    },
                ],
                ..Default::default()
            }],
            ..Default::default()
        };

        let raw_payload = build_crau_v2(&manifest, &blobs);
        let payload = Payload::open(&raw_payload).unwrap();
        let mut progress = Vec::new();
        let mut cb = |s: &str| progress.push(s.to_string());
        let kmi = payload.kernel_kmi(Some(&mut cb));
        assert_eq!(kmi.as_deref(), Some("android15-6.6"));
        // Middle op is index 2 (3/4)
        assert_eq!(
            progress.first().map(String::as_str),
            Some("- Analyzing boot partition 3/4")
        );
    }
}
