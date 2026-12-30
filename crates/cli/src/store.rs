// crates/cli/src/store.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! What must survive a restart: this device's key and the devices it trusts.

use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::net::SocketAddr;
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::PathBuf;

use anyphone_core::dial::Door;
use anyphone_core::secure::{Identity, Key};

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Known {
    pub key: Key,
    pub addrs: Vec<SocketAddr>,
    pub name: String,
    /// Disconnected by hand; also after a restart.
    pub parted: bool,
    /// Where a call still arrives meanwhile.
    pub door: Option<Door>,
}

/// Stands among the addresses, where versions that do not know it skip it.
const PARTED: &str = "parted";

pub struct Store {
    dir: PathBuf,
}

impl Store {
    pub fn open(dir: PathBuf) -> io::Result<Self> {
        fs::DirBuilder::new().recursive(true).mode(0o700).create(&dir)?;
        Ok(Self { dir })
    }

    /// `ANYPHONE_HOME`, else `~/.anyphone`. An adb shell has no home, hence the last resort.
    pub fn default_dir() -> PathBuf {
        let home = || std::env::var_os("HOME").filter(|h| h != "/").map(PathBuf::from);
        std::env::var_os("ANYPHONE_HOME")
            .map(PathBuf::from)
            .unwrap_or_else(|| home().unwrap_or_else(|| "/data/local/tmp".into()).join(".anyphone"))
    }

    pub fn identity(&self) -> io::Result<Identity> {
        let path = self.dir.join("identity");
        match fs::read(&path) {
            Ok(b) => b.as_slice().try_into().map(Identity::from_bytes).map_err(|_| {
                io::Error::new(io::ErrorKind::InvalidData, "identity file is damaged")
            }),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                let id = Identity::generate()?;
                self.write("identity", &*id.to_bytes())?;
                Ok(id)
            }
            Err(e) => Err(e),
        }
    }

    pub fn known(&self) -> io::Result<Vec<Known>> {
        match fs::read_to_string(self.dir.join("devices")) {
            Ok(s) => Ok(s.lines().filter_map(parse).collect()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(e),
        }
    }

    pub fn trust(&self, device: Known) -> io::Result<()> {
        let mut all = self.known()?;
        all.retain(|k| k.key != device.key);
        // Newest first: commands without a device name use the most recent one.
        all.insert(0, device);
        let text: String = all.iter().map(format).collect();
        self.write("devices", text.as_bytes())
    }

    pub fn forget(&self, key: &Key) -> io::Result<()> {
        let text: String = self.known()?.iter().filter(|k| k.key != *key).map(format).collect();
        self.write("devices", text.as_bytes())
    }

    /// Where to knock on a device's door after a restart, so it need not find out by itself.
    pub fn knock(&self, key: &Key) -> Option<(SocketAddr, u64)> {
        let all = fs::read_to_string(self.dir.join("knocks")).ok()?;
        let mut parts = all.lines().find_map(|l| l.strip_prefix(&hex(key)))?.split_whitespace();
        Some((parts.next()?.parse().ok()?, parts.next()?.parse().ok()?))
    }

    pub fn remember_knock(&self, key: &Key, at: (SocketAddr, u64)) -> io::Result<()> {
        if self.knock(key) == Some(at) {
            return Ok(());
        }
        let known = self.known()?;
        let others = known.iter().filter(|k| k.key != *key);
        let mut text: String = others
            .filter_map(|k| self.knock(&k.key).map(|(a, t)| format!("{} {a} {t}\n", hex(&k.key))))
            .collect();
        text += &format!("{} {} {}\n", hex(key), at.0, at.1);
        self.write("knocks", text.as_bytes())
    }

    /// Replaces the file in one step, so a crash leaves either the old or the new version.
    fn write(&self, name: &str, data: &[u8]) -> io::Result<()> {
        let tmp = self.dir.join(format!("{name}.new"));
        let mut f =
            OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(&tmp)?;
        f.write_all(data)?;
        f.sync_all()?;
        fs::rename(tmp, self.dir.join(name))
    }
}

fn hex(key: &Key) -> String {
    key.iter().map(|b| format!("{b:02x}")).collect()
}

fn format(k: &Known) -> String {
    let key = hex(&k.key);
    let mut addrs: Vec<String> = k.addrs.iter().map(ToString::to_string).collect();
    let door = k.door.map(|(port, token)| format!(":{port}:{token}")).unwrap_or_default();
    addrs.extend(k.parted.then(|| format!("{PARTED}{door}")));
    format!("{key} {} {}\n", addrs.join(","), k.name.replace(['\n', '\r'], " "))
}

fn parse(line: &str) -> Option<Known> {
    let mut parts = line.splitn(3, ' ');
    let (hex, addrs, name) = (parts.next()?, parts.next()?, parts.next()?);
    let mut key = [0u8; 32];
    if hex.len() != 64 || !hex.is_ascii() {
        return None;
    }
    for (i, b) in key.iter_mut().enumerate() {
        *b = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    let parted = addrs.split(',').find_map(|a| a.strip_prefix(PARTED));
    let door = parted.and_then(|d| d.strip_prefix(':')?.split_once(':'));
    let door = door.and_then(|(port, token)| Some((port.parse().ok()?, token.parse().ok()?)));
    let addrs = addrs.split(',').filter_map(|a| a.parse().ok()).collect();
    Some(Known { key, addrs, name: name.into(), parted: parted.is_some(), door })
}

#[cfg(test)]
#[allow(clippy::unwrap_used)]
mod tests {
    use super::*;
    use std::os::unix::fs::PermissionsExt;

    #[test]
    fn identity_and_devices_survive_a_restart() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path().join("s");
        let s = Store::open(dir.clone()).unwrap();
        let id = s.identity().unwrap().public;
        assert_eq!(s.identity().unwrap().public, id);
        let mode = fs::metadata(dir.join("identity")).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
        let mac = Known {
            key: [1; 32],
            addrs: vec!["10.0.0.2:47800".parse().unwrap()],
            name: "My Mac".into(),
            parted: true,
            door: Some((4711, u64::MAX)),
        };
        let phone =
            Known { key: [2; 32], addrs: vec![], name: "a\nb".into(), parted: false, door: None };
        s.trust(mac.clone()).unwrap();
        s.trust(phone).unwrap();
        s.trust(mac.clone()).unwrap();
        let known = Store::open(dir).unwrap().known().unwrap();
        assert_eq!((known.len(), &known[0], known[1].name.as_str()), (2, &mac, "a b"));
        assert!(!known[1].parted);
        let (one, two) = ("10.0.0.5:9".parse().unwrap(), "10.0.0.6:9".parse().unwrap());
        assert_eq!(s.knock(&[1; 32]), None);
        s.remember_knock(&[1; 32], (one, 7)).unwrap();
        s.remember_knock(&[2; 32], (two, u64::MAX)).unwrap();
        s.remember_knock(&[1; 32], (two, 8)).unwrap();
        assert_eq!(s.knock(&[1; 32]), Some((two, 8)));
        assert_eq!(s.knock(&[2; 32]), Some((two, u64::MAX)));
    }

    #[test]
    fn a_damaged_line_is_skipped() {
        assert_eq!(parse("zz 10.0.0.1:1 x"), None);
        assert_eq!(parse(""), None);
        assert_eq!(parse(&format!("{} - x", "é".repeat(32))), None);
    }
}
