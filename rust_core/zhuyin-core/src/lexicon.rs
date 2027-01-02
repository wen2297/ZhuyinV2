use crate::syllables_data::SYLLABLE_COUNT;
use std::fs::File;
use std::io;
use std::path::Path;

const MAGIC: &[u8; 8] = b"ZYV2LEX\0";
const MIN_VERSION: u32 = 1;
const MAX_VERSION: u32 = 2;
const HEADER_SIZE: usize = 64;
const NODE_RECORD_SIZE: usize = 12;
const EDGE_RECORD_SIZE: usize = 8;
const ENTRY_RECORD_SIZE: usize = 12;
const BIGRAM_RECORD_SIZE: usize = 12;
const ABSENT_NODE: u32 = 0xFFFF_FFFF;

#[cfg(unix)]
mod unix_mmap {
    use std::ffi::c_void;
    use std::io;

    const PROT_READ: i32 = 0x1;
    const MAP_PRIVATE: i32 = 0x2;

    extern "C" {
        fn mmap(
            addr: *mut c_void,
            length: usize,
            prot: i32,
            flags: i32,
            fd: i32,
            offset: i64,
        ) -> *mut c_void;
        fn munmap(addr: *mut c_void, length: usize) -> i32;
        fn getpagesize() -> i32;
    }

    pub struct MmapRegion {
        base_ptr: *mut c_void,
        mapped_len: usize,
        data_offset: usize,
        data_len: usize,
    }

    unsafe impl Send for MmapRegion {}
    unsafe impl Sync for MmapRegion {}

    impl MmapRegion {
        pub fn map_fd(fd: i32, offset: u64, length: usize) -> io::Result<Self> {
            if length == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidInput,
                    "mmap length must be non-zero",
                ));
            }
            let page_size = unsafe { getpagesize() };
            let page_size = if page_size > 0 {
                page_size as u64
            } else {
                4096u64
            };
            let aligned_offset = offset & !(page_size - 1);
            let delta = (offset - aligned_offset) as usize;
            let mapped_len = length
                .checked_add(delta)
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "mmap length overflow"))?;

            let ptr = unsafe {
                mmap(
                    std::ptr::null_mut(),
                    mapped_len,
                    PROT_READ,
                    MAP_PRIVATE,
                    fd,
                    aligned_offset as i64,
                )
            };
            if ptr == (usize::MAX as *mut c_void) {
                return Err(io::Error::last_os_error());
            }
            Ok(Self {
                base_ptr: ptr,
                mapped_len,
                data_offset: delta,
                data_len: length,
            })
        }

        #[inline]
        pub fn as_slice(&self) -> &[u8] {
            unsafe {
                let start = (self.base_ptr as *const u8).add(self.data_offset);
                std::slice::from_raw_parts(start, self.data_len)
            }
        }
    }

    impl Drop for MmapRegion {
        fn drop(&mut self) {
            unsafe {
                let _ = munmap(self.base_ptr, self.mapped_len);
            }
        }
    }
}

enum LexiconStorage {
    #[cfg(unix)]
    Mmap(unix_mmap::MmapRegion),
    Owned(Vec<u8>),
}

impl LexiconStorage {
    #[inline]
    fn as_bytes(&self) -> &[u8] {
        match self {
            #[cfg(unix)]
            LexiconStorage::Mmap(m) => m.as_slice(),
            LexiconStorage::Owned(v) => v.as_slice(),
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct LexiconEntry<'a> {
    pub text: &'a str,
    pub tones_packed: u32,
    pub score: i16,
}

impl<'a> LexiconEntry<'a> {
    #[inline]
    pub fn matches_tones(&self, req_tones: &[u8]) -> bool {
        for (i, &req) in req_tones.iter().enumerate() {
            if req != 0 {
                let entry_tone = ((self.tones_packed >> (3 * i)) & 0x7) as u8;
                if entry_tone != req {
                    return false;
                }
            }
        }
        true
    }

    #[inline]
    pub fn tone_at(&self, index: usize) -> u8 {
        ((self.tones_packed >> (3 * index)) & 0x7) as u8
    }
}

/// Zero-copy read-only static binary trie + collision bigram table backed by `mmap`.
pub struct StaticLexicon {
    storage: LexiconStorage,
    version: u32,
    root_table_off: usize,
    nodes_off: usize,
    nodes_count: usize,
    edges_off: usize,
    edges_count: usize,
    entries_off: usize,
    entries_count: usize,
    strings_off: usize,
    strings_len: usize,
    bigrams_off: usize,
    bigrams_count: usize,
}

#[inline]
fn read_u16_le(buf: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([buf[off], buf[off + 1]])
}

#[inline]
fn read_i16_le(buf: &[u8], off: usize) -> i16 {
    i16::from_le_bytes([buf[off], buf[off + 1]])
}

#[inline]
fn read_u32_le(buf: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

#[inline]
fn read_i32_le(buf: &[u8], off: usize) -> i32 {
    i32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
}

#[inline]
fn read_u64_le(buf: &[u8], off: usize) -> u64 {
    u64::from_le_bytes([
        buf[off],
        buf[off + 1],
        buf[off + 2],
        buf[off + 3],
        buf[off + 4],
        buf[off + 5],
        buf[off + 6],
        buf[off + 7],
    ])
}

#[inline]
fn hash_pair_with_sep(a: &str, sep: u8, b: &str) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for &byte in a.as_bytes() {
        h ^= byte as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h ^= sep as u64;
    h = h.wrapping_mul(0x100000001b3);
    for &byte in b.as_bytes() {
        h ^= byte as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

#[inline]
fn hash_bigram_pair(prev: &str, next: &str) -> u64 {
    hash_pair_with_sep(prev, 0x1f, next)
}

#[inline]
fn hash_skip_bigram_pair(prev2: &str, next: &str) -> u64 {
    hash_pair_with_sep(prev2, 0x1e, next)
}

impl StaticLexicon {
    #[cfg(unix)]
    pub fn from_fd(fd: i32, offset: u64, length: usize) -> io::Result<Self> {
        let region = unix_mmap::MmapRegion::map_fd(fd, offset, length)?;
        Self::from_storage(LexiconStorage::Mmap(region))
    }

    pub fn from_file<P: AsRef<Path>>(path: P) -> io::Result<Self> {
        let file = File::open(path)?;
        let len = file.metadata()?.len() as usize;
        #[cfg(unix)]
        {
            use std::os::unix::io::AsRawFd;
            let region = unix_mmap::MmapRegion::map_fd(file.as_raw_fd(), 0, len)?;
            Self::from_storage(LexiconStorage::Mmap(region))
        }
        #[cfg(not(unix))]
        {
            use std::io::Read;
            let mut file = file;
            let mut buf = Vec::with_capacity(len);
            file.read_to_end(&mut buf)?;
            Self::from_storage(LexiconStorage::Owned(buf))
        }
    }

    pub fn from_bytes(bytes: Vec<u8>) -> io::Result<Self> {
        Self::from_storage(LexiconStorage::Owned(bytes))
    }

    fn from_storage(storage: LexiconStorage) -> io::Result<Self> {
        let buf = storage.as_bytes();
        if buf.len() < HEADER_SIZE {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "lexicon file smaller than header",
            ));
        }
        if &buf[0..8] != MAGIC {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid lexicon magic",
            ));
        }
        let version = read_u32_le(buf, 8);
        if !(MIN_VERSION..=MAX_VERSION).contains(&version) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("unsupported lexicon version: {version}"),
            ));
        }
        let syllable_count = read_u32_le(buf, 12) as usize;
        if syllable_count != SYLLABLE_COUNT {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("syllable count mismatch: {syllable_count} != {SYLLABLE_COUNT}"),
            ));
        }

        let root_table_off = read_u32_le(buf, 16) as usize;
        let nodes_off = read_u32_le(buf, 20) as usize;
        let nodes_count = read_u32_le(buf, 24) as usize;
        let edges_off = read_u32_le(buf, 28) as usize;
        let edges_count = read_u32_le(buf, 32) as usize;
        let entries_off = read_u32_le(buf, 36) as usize;
        let entries_count = read_u32_le(buf, 40) as usize;
        let strings_off = read_u32_le(buf, 44) as usize;
        let strings_len = read_u32_le(buf, 48) as usize;
        let (bigrams_off, bigrams_count) = if version >= 2 {
            (read_u32_le(buf, 52) as usize, read_u32_le(buf, 56) as usize)
        } else {
            (0usize, 0usize)
        };

        let check_range = |off: usize, count: usize, elem_size: usize| -> io::Result<()> {
            let bytes = count
                .checked_mul(elem_size)
                .and_then(|n| off.checked_add(n))
                .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "section overflow"))?;
            if bytes > buf.len() {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "lexicon section out of bounds",
                ));
            }
            Ok(())
        };

        check_range(root_table_off, SYLLABLE_COUNT, 4)?;
        check_range(nodes_off, nodes_count, NODE_RECORD_SIZE)?;
        check_range(edges_off, edges_count, EDGE_RECORD_SIZE)?;
        check_range(entries_off, entries_count, ENTRY_RECORD_SIZE)?;
        check_range(strings_off, strings_len, 1)?;
        if bigrams_count > 0 {
            check_range(bigrams_off, bigrams_count, BIGRAM_RECORD_SIZE)?;
        }

        Ok(Self {
            storage,
            version,
            root_table_off,
            nodes_off,
            nodes_count,
            edges_off,
            edges_count,
            entries_off,
            entries_count,
            strings_off,
            strings_len,
            bigrams_off,
            bigrams_count,
        })
    }

    pub fn version(&self) -> u32 {
        self.version
    }

    pub fn byte_len(&self) -> usize {
        self.storage.as_bytes().len()
    }

    pub fn entry_count(&self) -> usize {
        self.entries_count
    }

    pub fn node_count(&self) -> usize {
        self.nodes_count
    }

    pub fn bigram_count(&self) -> usize {
        self.bigrams_count
    }

    #[inline]
    fn lookup_bigram_hash(&self, target: u64) -> i32 {
        let buf = self.storage.as_bytes();
        let mut lo = 0usize;
        let mut hi = self.bigrams_count;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let pos = self.bigrams_off + mid * BIGRAM_RECORD_SIZE;
            let key = read_u64_le(buf, pos);
            if key < target {
                lo = mid + 1;
            } else if key > target {
                hi = mid;
            } else {
                return read_i32_le(buf, pos + 8);
            }
        }
        0
    }

    /// Zero-copy O(log M) binary search in the v2 collision bigram table.
    /// Returns signed milli-log10 bonus/penalty (0 if pair is absent).
    #[inline]
    pub fn bigram_bonus(&self, prev: &str, next: &str) -> i32 {
        if self.bigrams_count == 0 || prev.is_empty() || next.is_empty() {
            return 0;
        }
        self.lookup_bigram_hash(hash_bigram_pair(prev, next))
    }

    /// Zero-copy O(log M) sentence-start (BOS) prior for `word`.
    #[inline]
    pub fn bos_bonus(&self, word: &str) -> i32 {
        if self.bigrams_count == 0 || word.is_empty() {
            return 0;
        }
        self.lookup_bigram_hash(hash_bigram_pair("^", word))
    }

    /// Zero-copy O(log M) sentence-end (EOS) prior for `word`.
    #[inline]
    pub fn eos_bonus(&self, word: &str) -> i32 {
        if self.bigrams_count == 0 || word.is_empty() {
            return 0;
        }
        self.lookup_bigram_hash(hash_bigram_pair(word, "$"))
    }

    /// Zero-copy O(log M) skip-bigram (prev2 -> next, skipping 1 word) bonus.
    #[inline]
    pub fn skip_bigram_bonus(&self, prev2: &str, next: &str) -> i32 {
        if self.bigrams_count == 0 || prev2.is_empty() || next.is_empty() {
            return 0;
        }
        self.lookup_bigram_hash(hash_skip_bigram_pair(prev2, next))
    }

    #[inline]
    pub fn root_child(&self, syllable_id: u16) -> Option<u32> {
        if (syllable_id as usize) >= SYLLABLE_COUNT {
            return None;
        }
        let buf = self.storage.as_bytes();
        let node_id = read_u32_le(buf, self.root_table_off + (syllable_id as usize) * 4);
        if node_id == ABSENT_NODE || (node_id as usize) >= self.nodes_count {
            None
        } else {
            Some(node_id)
        }
    }

    #[inline]
    fn node_meta(&self, node_id: u32) -> Option<(usize, usize, usize, usize)> {
        let idx = node_id as usize;
        if idx >= self.nodes_count {
            return None;
        }
        let buf = self.storage.as_bytes();
        let off = self.nodes_off + idx * NODE_RECORD_SIZE;
        let children_off = read_u32_le(buf, off) as usize;
        let children_cnt = read_u16_le(buf, off + 4) as usize;
        let entries_cnt = read_u16_le(buf, off + 6) as usize;
        let entries_off = read_u32_le(buf, off + 8) as usize;
        Some((children_off, children_cnt, entries_off, entries_cnt))
    }

    #[inline]
    pub fn step_child(&self, node_id: u32, syllable_id: u16) -> Option<u32> {
        let (c_off, c_cnt, _, _) = self.node_meta(node_id)?;
        if c_cnt == 0 || c_off + c_cnt > self.edges_count {
            return None;
        }
        let buf = self.storage.as_bytes();
        let mut lo = 0usize;
        let mut hi = c_cnt;
        while lo < hi {
            let mid = lo + (hi - lo) / 2;
            let edge_pos = self.edges_off + (c_off + mid) * EDGE_RECORD_SIZE;
            let key = read_u16_le(buf, edge_pos);
            if key < syllable_id {
                lo = mid + 1;
            } else if key > syllable_id {
                hi = mid;
            } else {
                let target = read_u32_le(buf, edge_pos + 4);
                return if (target as usize) < self.nodes_count {
                    Some(target)
                } else {
                    None
                };
            }
        }
        None
    }

    #[inline]
    pub fn node_entries_count(&self, node_id: u32) -> usize {
        self.node_meta(node_id).map(|(_, _, _, cnt)| cnt).unwrap_or(0)
    }

    #[inline]
    pub fn node_entry(&self, node_id: u32, index: usize) -> Option<LexiconEntry<'_>> {
        let (_, _, e_off, e_cnt) = self.node_meta(node_id)?;
        if index >= e_cnt || e_off + index >= self.entries_count {
            return None;
        }
        let buf = self.storage.as_bytes();
        let pos = self.entries_off + (e_off + index) * ENTRY_RECORD_SIZE;
        let text_off = read_u32_le(buf, pos) as usize;
        let tones_packed = read_u32_le(buf, pos + 4);
        let text_len = read_u16_le(buf, pos + 8) as usize;
        let score = read_i16_le(buf, pos + 10);
        if text_off + text_len > self.strings_len {
            return None;
        }
        let start = self.strings_off + text_off;
        let text = std::str::from_utf8(&buf[start..start + text_len]).ok()?;
        Some(LexiconEntry {
            text,
            tones_packed,
            score,
        })
    }

    pub fn collect_matching_entries<'a>(
        &'a self,
        node_id: u32,
        req_tones: &[u8],
        limit: usize,
        out: &mut Vec<LexiconEntry<'a>>,
    ) {
        let Some((_, _, e_off, e_cnt)) = self.node_meta(node_id) else {
            return;
        };
        if e_cnt == 0 || e_off + e_cnt > self.entries_count {
            return;
        }
        let buf = self.storage.as_bytes();
        let mut found = 0usize;
        for i in 0..e_cnt {
            let pos = self.entries_off + (e_off + i) * ENTRY_RECORD_SIZE;
            let tones_packed = read_u32_le(buf, pos + 4);
            let mut tone_ok = true;
            for (t_idx, &req) in req_tones.iter().enumerate() {
                if req != 0 && (((tones_packed >> (3 * t_idx)) & 0x7) as u8) != req {
                    tone_ok = false;
                    break;
                }
            }
            if !tone_ok {
                continue;
            }
            let text_off = read_u32_le(buf, pos) as usize;
            let text_len = read_u16_le(buf, pos + 8) as usize;
            let score = read_i16_le(buf, pos + 10);
            if text_off + text_len > self.strings_len {
                continue;
            }
            let start = self.strings_off + text_off;
            if let Ok(text) = std::str::from_utf8(&buf[start..start + text_len]) {
                out.push(LexiconEntry {
                    text,
                    tones_packed,
                    score,
                });
                found += 1;
                if found >= limit {
                    break;
                }
            }
        }
    }

    /// Phase 5 DP Bigram Fast-Lane: collects the top `base_limit` entries by unigram score,
    /// then scans up to `scan_limit` deeper tone-matching entries in the same node and rescues
    /// up to `rescue_limit` entries where `should_rescue(text)` returns true (e.g. strong
    /// bigram match against an active preceding word or personal lexicon boost).
    pub fn collect_matching_entries_with_rescue<'a, F>(
        &'a self,
        node_id: u32,
        req_tones: &[u8],
        base_limit: usize,
        scan_limit: usize,
        rescue_limit: usize,
        mut should_rescue: F,
        out: &mut Vec<LexiconEntry<'a>>,
    ) where
        F: FnMut(&str, i16) -> bool,
    {
        let Some((_, _, e_off, e_cnt)) = self.node_meta(node_id) else {
            return;
        };
        if e_cnt == 0 || e_off + e_cnt > self.entries_count {
            return;
        }
        let buf = self.storage.as_bytes();
        let mut matched = 0usize;
        let mut rescued = 0usize;
        let max_matched = base_limit + scan_limit;
        for i in 0..e_cnt {
            let pos = self.entries_off + (e_off + i) * ENTRY_RECORD_SIZE;
            let tones_packed = read_u32_le(buf, pos + 4);
            let mut tone_ok = true;
            for (t_idx, &req) in req_tones.iter().enumerate() {
                if req != 0 && (((tones_packed >> (3 * t_idx)) & 0x7) as u8) != req {
                    tone_ok = false;
                    break;
                }
            }
            if !tone_ok {
                continue;
            }
            let text_off = read_u32_le(buf, pos) as usize;
            let text_len = read_u16_le(buf, pos + 8) as usize;
            let score = read_i16_le(buf, pos + 10);
            if text_off + text_len > self.strings_len {
                continue;
            }
            let start = self.strings_off + text_off;
            let Ok(text) = std::str::from_utf8(&buf[start..start + text_len]) else {
                continue;
            };
            if matched < base_limit {
                out.push(LexiconEntry {
                    text,
                    tones_packed,
                    score,
                });
                matched += 1;
            } else {
                matched += 1;
                if rescue_limit > 0 && rescued < rescue_limit && should_rescue(text, score) {
                    out.push(LexiconEntry {
                        text,
                        tones_packed,
                        score,
                    });
                    rescued += 1;
                    if rescued >= rescue_limit {
                        break;
                    }
                }
                if matched >= max_matched {
                    break;
                }
            }
        }
    }
}
