//! Levenshtein distance for the `fuzzy-match-wasm-job` plugin.
//!
//! The crate compiles to a WebAssembly module (`wasm32-unknown-unknown`) that the plugin runs on the JVM with
//! Chicory. Wasm functions only take and return numbers, so the Java side passes a whole chunk of text pairs as bytes
//! in the module's linear memory.
//!
//! # Exports
//!
//! - `alloc(len) -> ptr`: reserves `len` bytes in linear memory for the caller to write into.
//! - `dealloc(ptr, len)`: releases a block returned by `alloc` with the same `len`.
//! - `levenshtein_batch(in_ptr, in_len, out_ptr) -> i32`: computes the distance of every pair in the input buffer.
//!
//! # Input buffer
//!
//! All integers are unsigned 32-bit little-endian:
//!
//! ```text
//! count | len(a1) a1 | len(b1) b1 | ... | len(aN) aN | len(bN) bN
//! ```
//!
//! Each text is UTF-8. `levenshtein_batch` writes `count` distances, as unsigned 32-bit little-endian integers, from
//! `out_ptr`; the caller reserves `4 * count` bytes there. It returns `count`, [`ERROR_MALFORMED`] if the buffer does not
//! follow the format, or [`ERROR_INVALID_UTF8`] if a text is not valid UTF-8.
//!
//! # Distance
//!
//! The distance counts single-character insertions, deletions and substitutions, where a character is a Unicode code
//! point. Java computes the same distance over `String.codePoints()`, so both sides agree on non-ASCII text.

use std::mem;
use std::slice;

/// Returned by `levenshtein_batch` when the input buffer does not follow the format.
pub const ERROR_MALFORMED: i32 = -1;

/// Returned by `levenshtein_batch` when a text is not valid UTF-8.
pub const ERROR_INVALID_UTF8: i32 = -2;

/// Why an input buffer could not be decoded.
#[derive(Debug, PartialEq, Eq)]
pub enum DecodeError {
    /// The buffer is shorter than its lengths announce, or has bytes left over.
    Malformed,
    /// A text is not valid UTF-8.
    InvalidUtf8,
}

impl DecodeError {
    fn code(&self) -> i32 {
        match self {
            DecodeError::Malformed => ERROR_MALFORMED,
            DecodeError::InvalidUtf8 => ERROR_INVALID_UTF8,
        }
    }
}

/// Returns the Levenshtein distance between `a` and `b`, counted in Unicode code points.
///
/// Uses two rows of the dynamic-programming table, so memory grows with the shorter text only.
pub fn levenshtein(a: &str, b: &str) -> u32 {
    let a: Vec<char> = a.chars().collect();
    let b: Vec<char> = b.chars().collect();
    let (longer, shorter) = if a.len() >= b.len() { (a, b) } else { (b, a) };

    let mut previous: Vec<u32> = (0..=shorter.len() as u32).collect();
    let mut current: Vec<u32> = vec![0; shorter.len() + 1];
    for (i, &long_char) in longer.iter().enumerate() {
        current[0] = i as u32 + 1;
        for (j, &short_char) in shorter.iter().enumerate() {
            let substitution = previous[j] + u32::from(long_char != short_char);
            let deletion = previous[j + 1] + 1;
            let insertion = current[j] + 1;
            current[j + 1] = substitution.min(deletion).min(insertion);
        }
        mem::swap(&mut previous, &mut current);
    }
    previous[shorter.len()]
}

/// Decodes an input buffer into its text pairs. See the crate documentation for the format.
pub fn decode_pairs(input: &[u8]) -> Result<Vec<(&str, &str)>, DecodeError> {
    let mut reader = Reader { input, position: 0 };
    let count = reader.read_u32()? as usize;
    // Each pair takes at least 8 bytes (two lengths), which bounds `count` before allocating.
    if count > input.len() / 8 {
        return Err(DecodeError::Malformed);
    }
    let mut pairs = Vec::with_capacity(count);
    for _ in 0..count {
        let a = reader.read_text()?;
        let b = reader.read_text()?;
        pairs.push((a, b));
    }
    if reader.position != input.len() {
        return Err(DecodeError::Malformed);
    }
    Ok(pairs)
}

/// Computes the distance of every pair in `input`, in order.
pub fn levenshtein_pairs(input: &[u8]) -> Result<Vec<u32>, DecodeError> {
    Ok(decode_pairs(input)?.iter().map(|(a, b)| levenshtein(a, b)).collect())
}

struct Reader<'a> {
    input: &'a [u8],
    position: usize,
}

impl<'a> Reader<'a> {
    fn take(&mut self, len: usize) -> Result<&'a [u8], DecodeError> {
        let end = self.position.checked_add(len).ok_or(DecodeError::Malformed)?;
        let bytes = self.input.get(self.position..end).ok_or(DecodeError::Malformed)?;
        self.position = end;
        Ok(bytes)
    }

    fn read_u32(&mut self) -> Result<u32, DecodeError> {
        let bytes = self.take(4)?;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    fn read_text(&mut self) -> Result<&'a str, DecodeError> {
        let len = self.read_u32()? as usize;
        std::str::from_utf8(self.take(len)?).map_err(|_| DecodeError::InvalidUtf8)
    }
}

/// Reserves `len` bytes in linear memory and returns their address.
#[no_mangle]
pub extern "C" fn alloc(len: u32) -> *mut u8 {
    let mut buffer = Vec::<u8>::with_capacity(len as usize);
    let pointer = buffer.as_mut_ptr();
    mem::forget(buffer);
    pointer
}

/// Releases a block returned by [`alloc`].
///
/// # Safety
///
/// `pointer` must come from `alloc(len)` with the same `len`, and must not be released twice.
#[no_mangle]
pub unsafe extern "C" fn dealloc(pointer: *mut u8, len: u32) {
    drop(Vec::from_raw_parts(pointer, 0, len as usize));
}

/// Computes the distance of every pair in the input buffer and writes them from `out_pointer`.
///
/// Returns the number of distances written, or a negative error code. See the crate documentation for the formats.
///
/// # Safety
///
/// `in_pointer` must point to `in_len` readable bytes, and `out_pointer` to `4 * count` writable bytes, where `count`
/// is the first integer of the input buffer.
#[no_mangle]
pub unsafe extern "C" fn levenshtein_batch(in_pointer: *const u8, in_len: u32, out_pointer: *mut u8) -> i32 {
    let input = slice::from_raw_parts(in_pointer, in_len as usize);
    match levenshtein_pairs(input) {
        Ok(distances) => {
            let output = slice::from_raw_parts_mut(out_pointer, distances.len() * 4);
            for (chunk, distance) in output.chunks_exact_mut(4).zip(&distances) {
                chunk.copy_from_slice(&distance.to_le_bytes());
            }
            distances.len() as i32
        }
        Err(error) => error.code(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode(pairs: &[(&str, &str)]) -> Vec<u8> {
        let mut buffer = (pairs.len() as u32).to_le_bytes().to_vec();
        for (a, b) in pairs {
            for text in [a, b] {
                buffer.extend_from_slice(&(text.len() as u32).to_le_bytes());
                buffer.extend_from_slice(text.as_bytes());
            }
        }
        buffer
    }

    #[test]
    fn distance_of_classic_examples() {
        assert_eq!(levenshtein("kitten", "sitting"), 3);
        assert_eq!(levenshtein("flaw", "lawn"), 2);
        assert_eq!(levenshtein("", "abc"), 3);
        assert_eq!(levenshtein("abc", ""), 3);
        assert_eq!(levenshtein("", ""), 0);
        assert_eq!(levenshtein("same", "same"), 0);
    }

    #[test]
    fn distance_is_symmetric() {
        assert_eq!(levenshtein("sitting", "kitten"), levenshtein("kitten", "sitting"));
    }

    #[test]
    fn distance_counts_code_points_not_bytes() {
        // "ñ" is two bytes in UTF-8 and "😀" four; each is one code point.
        assert_eq!(levenshtein("Peña", "Pena"), 1);
        assert_eq!(levenshtein("José", "Jose"), 1);
        assert_eq!(levenshtein("😀", "😃"), 1);
        assert_eq!(levenshtein("a😀b", "ab"), 1);
    }

    #[test]
    fn computes_every_pair_in_order() {
        let input = encode(&[("kitten", "sitting"), ("Peña", "Pena"), ("", "")]);
        assert_eq!(levenshtein_pairs(&input), Ok(vec![3, 1, 0]));
    }

    #[test]
    fn accepts_an_empty_batch() {
        assert_eq!(levenshtein_pairs(&encode(&[])), Ok(vec![]));
    }

    #[test]
    fn rejects_a_truncated_buffer() {
        let input = encode(&[("kitten", "sitting")]);
        assert_eq!(levenshtein_pairs(&input[..input.len() - 1]), Err(DecodeError::Malformed));
        assert_eq!(levenshtein_pairs(&input[..2]), Err(DecodeError::Malformed));
    }

    #[test]
    fn rejects_trailing_bytes() {
        let mut input = encode(&[("a", "b")]);
        input.push(0);
        assert_eq!(levenshtein_pairs(&input), Err(DecodeError::Malformed));
    }

    #[test]
    fn rejects_a_count_larger_than_the_buffer_allows() {
        assert_eq!(levenshtein_pairs(&u32::MAX.to_le_bytes()), Err(DecodeError::Malformed));
    }

    #[test]
    fn rejects_invalid_utf8() {
        let mut input = 1u32.to_le_bytes().to_vec();
        input.extend_from_slice(&1u32.to_le_bytes());
        input.push(0xFF);
        input.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(levenshtein_pairs(&input), Err(DecodeError::InvalidUtf8));
    }

    #[test]
    fn batch_export_writes_distances_and_returns_the_count() {
        let input = encode(&[("kitten", "sitting"), ("flaw", "lawn")]);
        let mut output = [0u8; 8];
        let written = unsafe { levenshtein_batch(input.as_ptr(), input.len() as u32, output.as_mut_ptr()) };
        assert_eq!(written, 2);
        assert_eq!(&output[..4], &3u32.to_le_bytes());
        assert_eq!(&output[4..], &2u32.to_le_bytes());
    }

    #[test]
    fn batch_export_returns_error_codes() {
        let mut output = [0u8; 4];
        let truncated = [1u8, 0];
        let code = unsafe { levenshtein_batch(truncated.as_ptr(), truncated.len() as u32, output.as_mut_ptr()) };
        assert_eq!(code, ERROR_MALFORMED);
    }
}
