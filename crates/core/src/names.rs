// crates/core/src/names.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Turning a name chosen by another device into a file in our folder, safely.

use std::fs::{self, OpenOptions};
use std::io;
use std::path::{Path, PathBuf};

const MAX_NAME: usize = 200;

/// Keeps only the last path component and removes what could mislead a person or a file system.
pub fn safe_name(raw: &str) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or_default();
    let mut name: String = base
        .chars()
        // Direction overrides can make "gpj.exe" read as "exe.jpg".
        .filter(|c| {
            !c.is_control() && !matches!(c, '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}')
        })
        .map(|c| if c == ':' { '_' } else { c })
        .collect();
    if name.starts_with('.') {
        name.replace_range(..1, "_");
    }
    while name.len() > MAX_NAME {
        // Shorten the stem and keep the extension.
        let stem_end =
            name.rfind('.').filter(|i| *i > 0 && name.len() - i <= 16).unwrap_or(name.len());
        let Some((last, _)) = name[..stem_end].char_indices().next_back() else { break };
        name.remove(last);
    }
    if name.trim().is_empty() {
        "file".into()
    } else {
        name
    }
}

/// Moves `part` to `dir/name`, or `name (1)` and so on. Never replaces an existing file.
pub fn claim(dir: &Path, name: &str, part: &Path) -> io::Result<PathBuf> {
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => name.split_at(i),
        _ => (name, ""),
    };
    for n in 0..10_000 {
        let path = match n {
            0 => dir.join(name),
            _ => dir.join(format!("{stem} ({n}){ext}")),
        };
        // Creating the name first is what makes this safe when two transfers finish together.
        match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(_) => return fs::rename(part, &path).map(|()| path),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
            Err(e) => return Err(e),
        }
    }
    Err(io::Error::new(io::ErrorKind::AlreadyExists, "too many files with this name"))
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;

    #[test]
    fn hostile_names_stay_inside_the_folder() {
        for (raw, want) in [
            ("../../etc/passwd", "passwd"),
            ("..\\..\\boot.ini", "boot.ini"),
            ("..", "_."),
            ("/", "file"),
            ("", "file"),
            (".bashrc", "_bashrc"),
            ("a\0b\n.txt", "ab.txt"),
            ("photo\u{202E}gpj.exe", "photogpj.exe"),
            ("वडापाव.jpg", "वडापाव.jpg"),
        ] {
            assert_eq!(safe_name(raw), want, "{raw:?}");
        }
        let long = safe_name(&format!("{}.jpeg", "é".repeat(400)));
        assert!(long.len() <= MAX_NAME && long.ends_with(".jpeg"));
    }

    #[test]
    fn existing_files_are_never_replaced() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("a.tar"), "old").unwrap();
        for want in ["a (1).tar", "a (2).tar"] {
            let part = dir.path().join("part");
            fs::write(&part, "new").unwrap();
            assert_eq!(claim(dir.path(), "a.tar", &part).unwrap(), dir.path().join(want));
        }
        assert_eq!(fs::read(dir.path().join("a.tar")).unwrap(), b"old");
    }
}
