use std::fs::{self, File};
use std::io::{self, Cursor, Read, Write};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

use bzip2::Compression as BzCompression;
use bzip2::write::BzEncoder;
use flate2::Compression as GzCompression;
use flate2::write::GzEncoder;
use lzma_rust2::{XzOptions, XzWriter};
use tempfile::tempdir;

use super::{
    ArchiveKind, ArchiveSink, ArchiveSourceProvider, CompressFormat, CompressSource, DirectFsSink,
    DirectFsSourceProvider, RAR_UNSUPPORTED_MSG, archive_base_name, archive_kind,
    compress_sevenz_local, compress_to_writer, extract_entry_local, extract_entry_local_bounded,
    extract_from_read, extract_local, extract_sevenz_local, is_single_compressed, is_tar_variant,
    list_local, sanitize_entry, single_entry_name,
};

fn build_sample_tar(entry_name: &str, payload: &[u8]) -> Vec<u8> {
    let mut tar_bytes = Vec::new();
    {
        let mut builder = tar::Builder::new(&mut tar_bytes);
        let mut header = tar::Header::new_gnu();
        header.set_entry_type(tar::EntryType::Regular);
        header.set_mode(0o644);
        header.set_size(payload.len() as u64);
        header.set_cksum();
        builder
            .append_data(&mut header, entry_name, payload)
            .expect("append tar entry");
        builder.finish().expect("finish tar");
    }
    tar_bytes
}

fn gzip_bytes(raw: &[u8]) -> Vec<u8> {
    let mut enc = GzEncoder::new(Vec::new(), GzCompression::fast());
    enc.write_all(raw).expect("gz write");
    enc.finish().expect("gz finish")
}

fn bzip2_bytes(raw: &[u8]) -> Vec<u8> {
    let mut enc = BzEncoder::new(Vec::new(), BzCompression::fast());
    enc.write_all(raw).expect("bz2 write");
    enc.finish().expect("bz2 finish")
}

fn xz_bytes(raw: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut enc = XzWriter::new(&mut out, XzOptions::with_preset(1)).expect("xz new");
    enc.write_all(raw).expect("xz write");
    enc.finish().expect("xz finish");
    out
}

/// Source provider that flips `cancelled` after reading `trigger_after` bytes from any stream.
struct CancelAfterBytesProvider {
    inner: DirectFsSourceProvider,
    trigger_after: usize,
    cancelled: Arc<AtomicBool>,
}

struct TriggerReader {
    inner: Box<dyn Read>,
    read_so_far: usize,
    trigger_after: usize,
    cancelled: Arc<AtomicBool>,
}

impl Read for TriggerReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.read_so_far += n;
        if self.read_so_far >= self.trigger_after {
            self.cancelled.store(true, Ordering::Relaxed);
        }
        Ok(n)
    }
}

impl ArchiveSourceProvider for CancelAfterBytesProvider {
    fn open_read(&mut self, source_path: &str) -> io::Result<Box<dyn Read>> {
        let inner = self.inner.open_read(source_path)?;
        Ok(Box::new(TriggerReader {
            inner,
            read_so_far: 0,
            trigger_after: self.trigger_after,
            cancelled: Arc::clone(&self.cancelled),
        }))
    }
}

/// Sink wrapper that flips `cancelled` mid-file after reading `trigger_after` bytes.
struct CancelMidExtractSink {
    inner: DirectFsSink,
    trigger_after: usize,
    cancelled: Arc<AtomicBool>,
}

struct TriggerSliceReader<'a> {
    inner: &'a mut dyn Read,
    read_so_far: usize,
    trigger_after: usize,
    cancelled: Arc<AtomicBool>,
}

impl Read for TriggerSliceReader<'_> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.read_so_far += n;
        if self.read_so_far >= self.trigger_after {
            self.cancelled.store(true, Ordering::Relaxed);
        }
        Ok(n)
    }
}

impl ArchiveSink for CancelMidExtractSink {
    fn mkdirs(&mut self, rel_dir: &str) -> io::Result<()> {
        self.inner.mkdirs(rel_dir)
    }

    fn write_file(
        &mut self,
        rel_path: &str,
        reader: &mut dyn Read,
        cancelled: &AtomicBool,
    ) -> io::Result<bool> {
        let mut wrapped = TriggerSliceReader {
            inner: reader,
            read_so_far: 0,
            trigger_after: self.trigger_after,
            cancelled: Arc::clone(&self.cancelled),
        };
        self.inner.write_file(rel_path, &mut wrapped, cancelled)
    }

    fn delete_file(&mut self, rel_path: &str) -> io::Result<()> {
        self.inner.delete_file(rel_path)
    }
}

#[test]
fn archive_kind_prefers_longest_suffix_and_covers_all_extensions() {
    assert_eq!(archive_kind("/sdcard/a.tar.gz"), Some(ArchiveKind::Gzip));
    assert_eq!(archive_kind("/sdcard/a.tgz"), Some(ArchiveKind::Gzip));
    assert_eq!(archive_kind("/sdcard/a.tar.bz2"), Some(ArchiveKind::Bzip2));
    assert_eq!(archive_kind("/sdcard/a.tbz2"), Some(ArchiveKind::Bzip2));
    assert_eq!(archive_kind("/sdcard/a.tar.xz"), Some(ArchiveKind::Xz));
    assert_eq!(archive_kind("/sdcard/a.txz"), Some(ArchiveKind::Xz));
    assert_eq!(archive_kind("/sdcard/a.tar"), Some(ArchiveKind::Tar));
    assert_eq!(archive_kind("/sdcard/a.gz"), Some(ArchiveKind::Gzip));
    assert_eq!(archive_kind("/sdcard/a.gzip"), Some(ArchiveKind::Gzip));
    assert_eq!(archive_kind("/sdcard/a.bz2"), Some(ArchiveKind::Bzip2));
    assert_eq!(archive_kind("/sdcard/a.xz"), Some(ArchiveKind::Xz));
    assert_eq!(archive_kind("/sdcard/a.zip"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.APK"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.apks"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.jar"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.aar"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.war"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.xapk"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.mtz"), Some(ArchiveKind::Zip));
    assert_eq!(archive_kind("/sdcard/a.7z"), Some(ArchiveKind::SevenZ));
    assert_eq!(archive_kind("/sdcard/a.rar"), Some(ArchiveKind::Rar));
    assert_eq!(archive_kind("/sdcard/readme.txt"), None);

    assert!(is_tar_variant("/tmp/a.tar.gz"));
    assert!(is_tar_variant("/tmp/a.tgz"));
    assert!(is_tar_variant("/tmp/a.tar.bz2"));
    assert!(is_tar_variant("/tmp/a.tbz2"));
    assert!(is_tar_variant("/tmp/a.tar.xz"));
    assert!(is_tar_variant("/tmp/a.txz"));
    assert!(!is_tar_variant("/tmp/a.gz"));
    assert!(!is_tar_variant("/tmp/a.tar"));

    assert!(is_single_compressed("/tmp/note.txt.gz"));
    assert!(is_single_compressed("/tmp/note.txt.gzip"));
    assert!(is_single_compressed("/tmp/note.txt.bz2"));
    assert!(is_single_compressed("/tmp/note.txt.xz"));
    assert!(!is_single_compressed("/tmp/a.tar.gz"));
    assert!(!is_single_compressed("/tmp/a.zip"));
    assert!(!is_single_compressed("/tmp/a.7z"));
}

#[test]
fn archive_base_name_strips_compound_suffixes_and_guards_dot_names() {
    assert_eq!(archive_base_name("/sdcard/Download/foo.zip"), "foo");
    assert_eq!(archive_base_name("/tmp/foo.tar.gz"), "foo");
    assert_eq!(archive_base_name("/tmp/foo.tar.bz2"), "foo");
    assert_eq!(archive_base_name("/tmp/foo.tar.xz"), "foo");
    assert_eq!(archive_base_name("/tmp/foo.7z"), "foo");
    assert_eq!(archive_base_name("/tmp/foo.txt.xz"), "foo.txt");
    assert_eq!(archive_base_name("/tmp/.txt.xz"), ".txt");
    assert_eq!(archive_base_name("/tmp/.zip"), "archive");
    assert_eq!(archive_base_name("/tmp/..zip"), "archive");
    assert_eq!(archive_base_name("/tmp/...zip"), "archive");
    assert_eq!(archive_base_name("/tmp/.tar.gz"), "archive");
    assert_eq!(archive_base_name("C:\\tmp\\bar.TAR.GZ"), "bar");
    assert_eq!(single_entry_name("/tmp/note.txt.xz"), "note.txt");
    assert_eq!(single_entry_name("/tmp/.xz"), "archive");
}

#[test]
fn sanitize_entry_blocks_zip_slip_and_normalizes_separators() {
    assert_eq!(sanitize_entry("/etc/passwd"), None);
    assert_eq!(sanitize_entry("\\etc\\passwd"), None);
    assert_eq!(sanitize_entry("../"), None);
    assert_eq!(sanitize_entry("./."), None);
    assert_eq!(sanitize_entry(""), None);
    assert_eq!(
        sanitize_entry("../../etc/passwd").as_deref(),
        Some("etc/passwd")
    );
    assert_eq!(
        sanitize_entry("dir\\file.txt").as_deref(),
        Some("dir/file.txt")
    );
    assert_eq!(
        sanitize_entry("a/./b/../c//d.txt").as_deref(),
        Some("a/b/c/d.txt")
    );
}

#[test]
fn list_preview_and_extract_work_across_all_formats_and_reject_rar() {
    let temp = tempdir().expect("tempdir");
    let root = temp.path();
    let payload = b"hello-yusu-archive\n";
    let cancelled = AtomicBool::new(false);

    let tar_bytes = build_sample_tar("dir/hello.txt", payload);

    // 1. Plain .tar
    let tar_path = root.join("sample.tar");
    fs::write(&tar_path, &tar_bytes).expect("write tar");
    let tar_items = list_local(&tar_path, "sample.tar", 100).expect("list tar");
    assert_eq!(tar_items.len(), 1);
    assert_eq!(tar_items[0].name, "dir/hello.txt");
    let preview_tar = root.join("p-tar.txt");
    extract_entry_local(&tar_path, "sample.tar", "dir/hello.txt", &preview_tar)
        .expect("preview tar");
    assert_eq!(fs::read(&preview_tar).expect("read"), payload);
    let out_tar = root.join("out-tar");
    let mut sink = DirectFsSink::new(&out_tar);
    let res = extract_local(&tar_path, "sample.tar", &mut sink, &cancelled).expect("extract tar");
    assert_eq!(res.files, 1);
    assert_eq!(fs::read(out_tar.join("dir/hello.txt")).unwrap(), payload);

    // 2. .tar.gz and .tgz
    let tar_gz_path = root.join("sample.tar.gz");
    fs::write(&tar_gz_path, gzip_bytes(&tar_bytes)).expect("write tar.gz");
    let gz_items = list_local(&tar_gz_path, "sample.tar.gz", 100).expect("list tar.gz");
    assert_eq!(gz_items[0].name, "dir/hello.txt");
    let preview_gz = root.join("p-gz.txt");
    extract_entry_local(&tar_gz_path, "sample.tar.gz", "dir/hello.txt", &preview_gz)
        .expect("preview tar.gz");
    assert_eq!(fs::read(&preview_gz).unwrap(), payload);
    let out_tgz = root.join("out-tgz");
    let mut sink = DirectFsSink::new(&out_tgz);
    let res_tgz = extract_from_read(
        Box::new(File::open(&tar_gz_path).unwrap()),
        "/tmp/sample.tgz",
        &mut sink,
        &cancelled,
    )
    .expect("extract tgz");
    assert_eq!(res_tgz.files, 1);
    assert_eq!(fs::read(out_tgz.join("dir/hello.txt")).unwrap(), payload);

    // 3. .tar.bz2
    let tar_bz2_path = root.join("sample.tar.bz2");
    fs::write(&tar_bz2_path, bzip2_bytes(&tar_bytes)).expect("write tar.bz2");
    let out_bz2 = root.join("out-bz2");
    let mut sink = DirectFsSink::new(&out_bz2);
    let res_bz2 = extract_from_read(
        Box::new(File::open(&tar_bz2_path).unwrap()),
        "sample.tar.bz2",
        &mut sink,
        &cancelled,
    )
    .expect("extract tar.bz2");
    assert_eq!(res_bz2.files, 1);
    assert_eq!(fs::read(out_bz2.join("dir/hello.txt")).unwrap(), payload);

    // 4. .tar.xz
    let tar_xz_path = root.join("sample.tar.xz");
    fs::write(&tar_xz_path, xz_bytes(&tar_bytes)).expect("write tar.xz");
    let out_xz = root.join("out-xz");
    let mut sink = DirectFsSink::new(&out_xz);
    let res_xz = extract_from_read(
        Box::new(File::open(&tar_xz_path).unwrap()),
        "sample.tar.xz",
        &mut sink,
        &cancelled,
    )
    .expect("extract tar.xz");
    assert_eq!(res_xz.files, 1);
    assert_eq!(fs::read(out_xz.join("dir/hello.txt")).unwrap(), payload);

    // 5. Single-stream .gz / .bz2 / .xz
    for (name, bytes) in [
        ("note.txt.gz", gzip_bytes(payload)),
        ("note.txt.bz2", bzip2_bytes(payload)),
        ("note.txt.xz", xz_bytes(payload)),
    ] {
        let p = root.join(name);
        fs::write(&p, bytes).expect("write single");
        let items = list_local(&p, name, 10).expect("list single");
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].name, "note.txt");
        assert_eq!(items[0].size, -1);

        let preview = root.join(format!("preview-{name}"));
        extract_entry_local(&p, name, "note.txt", &preview).expect("preview single");
        assert_eq!(fs::read(&preview).unwrap(), payload);

        let out_dir = root.join(format!("out-{name}"));
        let mut sink = DirectFsSink::new(&out_dir);
        let res = extract_from_read(
            Box::new(File::open(&p).unwrap()),
            name,
            &mut sink,
            &cancelled,
        )
        .expect("extract single");
        assert_eq!(res.files, 1);
        assert_eq!(fs::read(out_dir.join("note.txt")).unwrap(), payload);
    }

    // 6. .rar fails explicitly across all entrypoints
    let rar_path = root.join("a.rar");
    fs::write(&rar_path, b"Rar!").expect("write dummy rar");

    let err_list = list_local(&rar_path, "a.rar", 10).unwrap_err();
    assert_eq!(err_list.kind(), io::ErrorKind::Unsupported);
    assert_eq!(err_list.to_string(), RAR_UNSUPPORTED_MSG);

    let err_entry =
        extract_entry_local(&rar_path, "a.rar", "x", &root.join("rar-out")).unwrap_err();
    assert_eq!(err_entry.kind(), io::ErrorKind::Unsupported);
    assert_eq!(err_entry.to_string(), RAR_UNSUPPORTED_MSG);

    let mut sink = DirectFsSink::new(root.join("rar-dir"));
    let err_stream = extract_from_read(
        Box::new(Cursor::new(Vec::<u8>::new())),
        "/tmp/a.rar",
        &mut sink,
        &cancelled,
    )
    .unwrap_err();
    assert_eq!(err_stream.kind(), io::ErrorKind::Unsupported);
    assert_eq!(err_stream.to_string(), RAR_UNSUPPORTED_MSG);

    let err_local = extract_local(&rar_path, "a.rar", &mut sink, &cancelled).unwrap_err();
    assert_eq!(err_local.kind(), io::ErrorKind::Unsupported);
    assert_eq!(err_local.to_string(), RAR_UNSUPPORTED_MSG);
}

#[test]
fn compress_and_roundtrip_folder_tree_in_zip_tar_long_name_and_7z() {
    let temp = tempdir().expect("tempdir");
    let root = temp.path();

    let src = root.join("src");
    let nested = src.join("nested");
    fs::create_dir_all(&nested).expect("mkdirs");
    let a = src.join("a.txt");
    let b = nested.join("b.txt");
    fs::write(&a, b"A").expect("write a");
    fs::write(&b, b"B").expect("write b");

    let long_segment = "long_directory_component_0123456789abcdef".repeat(3);
    let long_name = format!("src/{long_segment}/deep_file_name.txt");
    assert!(long_name.len() > 100);
    let long_file = src.join("long.txt");
    fs::write(&long_file, b"LONG-TAR-PAYLOAD").expect("write long");

    let sources = vec![
        CompressSource {
            name: "src/".to_string(),
            path: None,
            is_dir: true,
            size: 0,
        },
        CompressSource {
            name: "src/a.txt".to_string(),
            path: Some(a.to_string_lossy().into_owned()),
            is_dir: false,
            size: 1,
        },
        CompressSource {
            name: "src/nested/".to_string(),
            path: None,
            is_dir: true,
            size: 0,
        },
        CompressSource {
            name: "src/nested/b.txt".to_string(),
            path: Some(b.to_string_lossy().into_owned()),
            is_dir: false,
            size: 1,
        },
        CompressSource {
            name: long_name.clone(),
            path: Some(long_file.to_string_lossy().into_owned()),
            is_dir: false,
            size: 16,
        },
    ];

    let cancelled = AtomicBool::new(false);
    let mut provider = DirectFsSourceProvider;

    // 1. ZIP roundtrip (both local and streaming extraction)
    let zip_path = root.join("out.zip");
    let mut zip_progress = Vec::new();
    {
        let mut out = File::create(&zip_path).expect("create zip");
        let res = compress_to_writer(
            &sources,
            &mut out,
            CompressFormat::Zip,
            &mut provider,
            &cancelled,
            &mut |n| zip_progress.push(n),
        )
        .expect("compress zip");
        assert_eq!(res.files, 3);
        assert!(!res.cancelled);
    }
    assert_eq!(zip_progress, vec![1, 2, 3]);
    let zip_items = list_local(&zip_path, "out.zip", 100).expect("list zip");
    assert_eq!(zip_items.len(), 5);
    let preview_zip = root.join("p-zip-b.txt");
    extract_entry_local(&zip_path, "out.zip", "src/nested/b.txt", &preview_zip)
        .expect("preview zip");
    assert_eq!(fs::read_to_string(&preview_zip).unwrap(), "B");
    let preview_bounded = root.join("p-zip-bounded.txt");
    extract_entry_local_bounded(&zip_path, "out.zip", &long_name, &preview_bounded, 4)
        .expect("bounded preview");
    assert_eq!(fs::read_to_string(&preview_bounded).unwrap(), "LONG");

    let out_zip_local = root.join("out-zip-local");
    let mut sink = DirectFsSink::new(&out_zip_local);
    let res = extract_local(&zip_path, "out.zip", &mut sink, &cancelled).expect("extract zip");
    assert_eq!(res.files, 3);
    assert_eq!(
        fs::read_to_string(out_zip_local.join(&long_name)).unwrap(),
        "LONG-TAR-PAYLOAD"
    );

    let out_zip_stream = root.join("out-zip-stream");
    let mut sink = DirectFsSink::new(&out_zip_stream);
    let res = extract_from_read(
        Box::new(File::open(&zip_path).unwrap()),
        "out.zip",
        &mut sink,
        &cancelled,
    )
    .expect("extract zip stream");
    assert_eq!(res.files, 3);
    assert_eq!(
        fs::read_to_string(out_zip_stream.join("src/nested/b.txt")).unwrap(),
        "B"
    );

    // 2. TAR roundtrip including >100-byte filename
    let tar_path = root.join("out.tar");
    let mut tar_progress = Vec::new();
    {
        let mut out = File::create(&tar_path).expect("create tar");
        let res = compress_to_writer(
            &sources,
            &mut out,
            CompressFormat::Tar,
            &mut provider,
            &cancelled,
            &mut |n| tar_progress.push(n),
        )
        .expect("compress tar");
        assert_eq!(res.files, 3);
        assert!(!res.cancelled);
    }
    assert_eq!(tar_progress, vec![1, 2, 3]);
    let tar_items = list_local(&tar_path, "out.tar", 100).expect("list tar");
    let tar_names: Vec<&str> = tar_items.iter().map(|i| i.name.as_str()).collect();
    assert_eq!(
        tar_names,
        vec![
            "src/",
            "src/a.txt",
            "src/nested/",
            "src/nested/b.txt",
            long_name.as_str()
        ]
    );
    let out_tar = root.join("out-tar");
    let mut sink = DirectFsSink::new(&out_tar);
    let res = extract_local(&tar_path, "out.tar", &mut sink, &cancelled).expect("extract tar");
    assert_eq!(res.files, 3);
    assert_eq!(
        fs::read_to_string(out_tar.join(&long_name)).unwrap(),
        "LONG-TAR-PAYLOAD"
    );

    // 3. 7z roundtrip
    let sevenz_path = root.join("out.7z");
    let mut sz_progress = Vec::new();
    let sz_res = compress_sevenz_local(
        &sources,
        &sevenz_path,
        &mut provider,
        &cancelled,
        &mut |n| sz_progress.push(n),
    )
    .expect("compress 7z");
    assert_eq!(sz_res.files, 3);
    assert!(!sz_res.cancelled);
    assert_eq!(sz_progress, vec![1, 2, 3]);

    let sz_items = list_local(&sevenz_path, "out.7z", 100).expect("list 7z");
    let sz_names: Vec<&str> = sz_items.iter().map(|i| i.name.as_str()).collect();
    assert_eq!(
        sz_names,
        vec![
            "src/",
            "src/a.txt",
            "src/nested/",
            "src/nested/b.txt",
            long_name.as_str()
        ]
    );
    let preview_7z = root.join("p-7z.txt");
    extract_entry_local(&sevenz_path, "out.7z", "src/nested/b.txt", &preview_7z)
        .expect("preview 7z");
    assert_eq!(fs::read_to_string(&preview_7z).unwrap(), "B");

    let out_7z = root.join("out-7z");
    let mut sink = DirectFsSink::new(&out_7z);
    let res = extract_sevenz_local(&sevenz_path, &mut sink, &cancelled).expect("extract 7z");
    assert_eq!(res.files, 3);
    assert_eq!(
        fs::read_to_string(out_7z.join(&long_name)).unwrap(),
        "LONG-TAR-PAYLOAD"
    );
}

#[test]
fn mid_file_cancellation_works_cleanly_for_zip_tar_and_7z_compress_and_extract() {
    let temp = tempdir().expect("tempdir");
    let root = temp.path();

    // Large payload (192 KiB = 3 x 64 KiB chunks) with compressible pattern so debug LZMA2 is fast.
    let pattern = b"YuSU-Archive-Cancel-Test-Payload-0123456789ABCDEF\n";
    let mut big_data = Vec::with_capacity(192 * 1024);
    while big_data.len() < 192 * 1024 {
        let take = (192 * 1024 - big_data.len()).min(pattern.len());
        big_data.extend_from_slice(&pattern[..take]);
    }
    let big_file = root.join("big.bin");
    fs::write(&big_file, &big_data).expect("write big file");
    let sources = vec![CompressSource {
        name: "big.bin".to_string(),
        path: Some(big_file.to_string_lossy().into_owned()),
        is_dir: false,
        size: big_data.len() as u64,
    }];

    // --- Mid-file compression cancellation ---
    // 1. ZIP compress cancel
    let cancel_zip = Arc::new(AtomicBool::new(false));
    let mut provider = CancelAfterBytesProvider {
        inner: DirectFsSourceProvider,
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_zip),
    };
    let mut zip_buf = Vec::new();
    let res = compress_to_writer(
        &sources,
        &mut zip_buf,
        CompressFormat::Zip,
        &mut provider,
        &cancel_zip,
        &mut |_| {},
    )
    .expect("zip compress cancel must not error");
    assert!(res.cancelled);
    assert_eq!(res.files, 0);

    // 2. TAR compress cancel (must NOT throw truncated-entry error!)
    let cancel_tar = Arc::new(AtomicBool::new(false));
    let mut provider = CancelAfterBytesProvider {
        inner: DirectFsSourceProvider,
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_tar),
    };
    let mut tar_buf = Vec::new();
    let res = compress_to_writer(
        &sources,
        &mut tar_buf,
        CompressFormat::Tar,
        &mut provider,
        &cancel_tar,
        &mut |_| {},
    )
    .expect("tar compress cancel must not error");
    assert!(res.cancelled);
    assert_eq!(res.files, 0);

    // 3. 7z compress cancel (must NOT error AND must delete partial output file!)
    let cancel_7z = Arc::new(AtomicBool::new(false));
    let mut provider = CancelAfterBytesProvider {
        inner: DirectFsSourceProvider,
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_7z),
    };
    let out_7z = root.join("cancelled.7z");
    let res = compress_sevenz_local(&sources, &out_7z, &mut provider, &cancel_7z, &mut |_| {})
        .expect("7z compress cancel must not error");
    assert!(res.cancelled);
    assert_eq!(res.files, 0);
    assert!(
        !out_7z.exists(),
        "partial 7z file must be deleted on cancel"
    );

    // --- Build complete archives to test mid-file extraction cancellation ---
    let no_cancel = AtomicBool::new(false);
    let mut direct_provider = DirectFsSourceProvider;

    let full_zip = root.join("full.zip");
    {
        let mut f = File::create(&full_zip).unwrap();
        compress_to_writer(
            &sources,
            &mut f,
            CompressFormat::Zip,
            &mut direct_provider,
            &no_cancel,
            &mut |_| {},
        )
        .unwrap();
    }
    let full_tar = root.join("full.tar");
    {
        let mut f = File::create(&full_tar).unwrap();
        compress_to_writer(
            &sources,
            &mut f,
            CompressFormat::Tar,
            &mut direct_provider,
            &no_cancel,
            &mut |_| {},
        )
        .unwrap();
    }
    let full_7z = root.join("full.7z");
    compress_sevenz_local(
        &sources,
        &full_7z,
        &mut direct_provider,
        &no_cancel,
        &mut |_| {},
    )
    .unwrap();

    // 4. ZIP extract cancel
    let cancel_ex_zip = Arc::new(AtomicBool::new(false));
    let ex_zip_dir = root.join("ex-zip-cancel");
    let mut sink = CancelMidExtractSink {
        inner: DirectFsSink::new(&ex_zip_dir),
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_ex_zip),
    };
    let res = extract_local(&full_zip, "full.zip", &mut sink, &cancel_ex_zip)
        .expect("zip extract cancel must not error");
    assert_eq!(res.files, 0);
    assert!(
        !ex_zip_dir.join("big.bin").exists(),
        "partial extracted zip file must be rolled back"
    );

    // 5. TAR extract cancel
    let cancel_ex_tar = Arc::new(AtomicBool::new(false));
    let ex_tar_dir = root.join("ex-tar-cancel");
    let mut sink = CancelMidExtractSink {
        inner: DirectFsSink::new(&ex_tar_dir),
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_ex_tar),
    };
    let res = extract_local(&full_tar, "full.tar", &mut sink, &cancel_ex_tar)
        .expect("tar extract cancel must not error");
    assert_eq!(res.files, 0);
    assert!(
        !ex_tar_dir.join("big.bin").exists(),
        "partial extracted tar file must be rolled back"
    );

    // 6. 7z extract cancel
    let cancel_ex_7z = Arc::new(AtomicBool::new(false));
    let ex_7z_dir = root.join("ex-7z-cancel");
    let mut sink = CancelMidExtractSink {
        inner: DirectFsSink::new(&ex_7z_dir),
        trigger_after: 64 * 1024,
        cancelled: Arc::clone(&cancel_ex_7z),
    };
    let res = extract_sevenz_local(&full_7z, &mut sink, &cancel_ex_7z)
        .expect("7z extract cancel must not error");
    assert_eq!(res.files, 0);
    assert!(
        !ex_7z_dir.join("big.bin").exists(),
        "partial extracted 7z file must be rolled back"
    );
}

#[test]
fn extraction_skips_unsafe_entries_without_writing_outside_root() {
    let temp = tempdir().expect("tempdir");
    let root = temp.path();

    // Craft a ZIP containing an absolute path entry and a normal entry.
    let zip_path = root.join("unsafe.zip");
    {
        let file = File::create(&zip_path).unwrap();
        let mut zw = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default();
        zw.start_file("/etc/evil.txt", opts).unwrap();
        zw.write_all(b"nope").unwrap();
        zw.start_file("safe/good.txt", opts).unwrap();
        zw.write_all(b"ok").unwrap();
        zw.finish().unwrap();
    }

    let out_dir = root.join("extracted");
    let mut sink = DirectFsSink::new(&out_dir);
    let cancelled = AtomicBool::new(false);
    let res = extract_local(&zip_path, "unsafe.zip", &mut sink, &cancelled).unwrap();
    assert_eq!(res.files, 1);
    assert_eq!(res.skipped, 1);
    assert_eq!(
        fs::read_to_string(out_dir.join("safe/good.txt")).unwrap(),
        "ok"
    );
}
