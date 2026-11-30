use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::Path;

/// Random-access byte source backed by a local file, an in-memory buffer,
/// or a remote HTTP Range channel.
pub trait RangeReader {
    fn len(&self) -> u64;

    fn is_empty(&self) -> bool {
        self.len() == 0
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()>;

    fn read_range(&self, offset: u64, max_len: usize) -> io::Result<Vec<u8>> {
        let total = self.len();
        if offset >= total || max_len == 0 {
            return Ok(Vec::new());
        }
        let avail = total - offset;
        let to_read = usize::try_from(avail.min(max_len as u64)).unwrap_or(max_len);
        let mut buf = vec![0u8; to_read];
        self.read_exact_at(offset, &mut buf)?;
        Ok(buf)
    }
}

impl<T: RangeReader + ?Sized> RangeReader for &T {
    fn len(&self) -> u64 {
        (**self).len()
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        (**self).read_exact_at(offset, buf)
    }
}

impl RangeReader for [u8] {
    fn len(&self) -> u64 {
        self.len() as u64
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let start = usize::try_from(offset).map_err(|_| {
            io::Error::new(io::ErrorKind::UnexpectedEof, "range offset out of bounds")
        })?;
        let end = start
            .checked_add(buf.len())
            .ok_or_else(|| io::Error::new(io::ErrorKind::UnexpectedEof, "range length overflow"))?;
        if end > self.len() {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "unexpected EOF in byte slice",
            ));
        }
        buf.copy_from_slice(&self[start..end]);
        Ok(())
    }
}

impl RangeReader for Vec<u8> {
    fn len(&self) -> u64 {
        self.as_slice().len() as u64
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        self.as_slice().read_exact_at(offset, buf)
    }
}

/// Zero-copy sub-range view over an existing [`RangeReader`].
pub struct SliceReader<'a, R: RangeReader + ?Sized> {
    inner: &'a R,
    base: u64,
    len: u64,
}

impl<'a, R: RangeReader + ?Sized> SliceReader<'a, R> {
    pub fn new(inner: &'a R, base: u64, len: u64) -> io::Result<Self> {
        let end = base
            .checked_add(len)
            .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "slice range overflow"))?;
        if end > inner.len() {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "slice exceeds underlying reader length",
            ));
        }
        Ok(Self { inner, base, len })
    }
}

impl<R: RangeReader + ?Sized> RangeReader for SliceReader<'_, R> {
    fn len(&self) -> u64 {
        self.len
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        let end = offset
            .checked_add(buf.len() as u64)
            .ok_or_else(|| io::Error::new(io::ErrorKind::UnexpectedEof, "slice read overflow"))?;
        if end > self.len {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "read past end of slice",
            ));
        }
        self.inner.read_exact_at(self.base + offset, buf)
    }
}

/// Local file implementation of [`RangeReader`].
pub struct FileRangeReader {
    file: File,
    len: u64,
}

impl FileRangeReader {
    pub fn open(path: impl AsRef<Path>) -> io::Result<Self> {
        let file = File::open(path)?;
        Self::from_file(file)
    }

    pub fn from_file(file: File) -> io::Result<Self> {
        let len = file.metadata()?.len();
        Ok(Self { file, len })
    }
}

impl RangeReader for FileRangeReader {
    fn len(&self) -> u64 {
        self.len
    }

    fn read_exact_at(&self, offset: u64, buf: &mut [u8]) -> io::Result<()> {
        #[cfg(unix)]
        {
            use std::os::unix::fs::FileExt;
            self.file.read_exact_at(buf, offset)
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::FileExt;
            let mut pos = offset;
            let mut remaining = buf;
            while !remaining.is_empty() {
                let n = self.file.seek_read(remaining, pos)?;
                if n == 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "unexpected EOF reading file",
                    ));
                }
                pos = pos.checked_add(n as u64).ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidInput, "file offset overflow")
                })?;
                remaining = &mut remaining[n..];
            }
            Ok(())
        }
    }
}

/// [`Read`] + [`Seek`] adapter over any [`RangeReader`], e.g. for `zip::ZipArchive`.
pub struct RangeReadSeek<'a, R: RangeReader + ?Sized> {
    reader: &'a R,
    pos: u64,
}

impl<'a, R: RangeReader + ?Sized> RangeReadSeek<'a, R> {
    pub const fn new(reader: &'a R) -> Self {
        Self { reader, pos: 0 }
    }
}

impl<R: RangeReader + ?Sized> Read for RangeReadSeek<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let total = self.reader.len();
        if self.pos >= total || buf.is_empty() {
            return Ok(0);
        }
        let avail = total - self.pos;
        let to_read = usize::try_from(avail.min(buf.len() as u64)).unwrap_or(buf.len());
        self.reader.read_exact_at(self.pos, &mut buf[..to_read])?;
        self.pos += to_read as u64;
        Ok(to_read)
    }
}

impl<R: RangeReader + ?Sized> Seek for RangeReadSeek<'_, R> {
    fn seek(&mut self, style: SeekFrom) -> io::Result<u64> {
        let new_pos = match style {
            SeekFrom::Start(offset) => offset,
            SeekFrom::End(delta) => {
                let base = i128::from(self.reader.len());
                let target = base + i128::from(delta);
                u64::try_from(target).map_err(|_| {
                    io::Error::new(io::ErrorKind::InvalidInput, "seek before start or overflow")
                })?
            }
            SeekFrom::Current(delta) => {
                let base = i128::from(self.pos);
                let target = base + i128::from(delta);
                u64::try_from(target).map_err(|_| {
                    io::Error::new(io::ErrorKind::InvalidInput, "seek before start or overflow")
                })?
            }
        };
        self.pos = new_pos;
        Ok(self.pos)
    }
}

/// Sequential [`Read`] view over a specific `[offset, offset + len)` range of a [`RangeReader`].
pub(crate) struct RangeSliceRead<'a, R: RangeReader + ?Sized> {
    reader: &'a R,
    offset: u64,
    remaining: u64,
}

impl<'a, R: RangeReader + ?Sized> RangeSliceRead<'a, R> {
    pub(crate) const fn new(reader: &'a R, offset: u64, len: u64) -> Self {
        Self {
            reader,
            offset,
            remaining: len,
        }
    }
}

impl<R: RangeReader + ?Sized> Read for RangeSliceRead<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.remaining == 0 || buf.is_empty() {
            return Ok(0);
        }
        let to_read = usize::try_from(self.remaining.min(buf.len() as u64)).unwrap_or(buf.len());
        self.reader
            .read_exact_at(self.offset, &mut buf[..to_read])?;
        self.offset += to_read as u64;
        self.remaining -= to_read as u64;
        Ok(to_read)
    }
}
