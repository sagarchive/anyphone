// crates/core/src/sys.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The operating-system calls no safe wrapper covers.
#![allow(unsafe_code)]

use std::ffi::CStr;
use std::io;
use std::net::{IpAddr, SocketAddr, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;

#[cfg(any(target_os = "linux", target_os = "android"))]
const TCP_NOTSENT_LOWAT: libc::c_int = 25;
/// From xnu `bsd/netinet/tcp.h`.
#[cfg(target_vendor = "apple")]
const TCP_NOTSENT_LOWAT: libc::c_int = 0x201;

/// Reports the socket writable only while fewer than `bytes` are waiting in it.
pub fn set_notsent_lowat(socket: &TcpStream, bytes: u32) -> io::Result<()> {
    let value = bytes as libc::c_int;
    // SAFETY: the descriptor is open for the whole call because `socket` is borrowed, and the
    // pointer and length describe a live `c_int`.
    let rc = unsafe {
        libc::setsockopt(
            socket.as_raw_fd(),
            libc::IPPROTO_TCP,
            TCP_NOTSENT_LOWAT,
            std::ptr::from_ref(&value).cast(),
            size_of::<libc::c_int>() as libc::socklen_t,
        )
    };
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// Whether the way to `to` leads over the mobile network. A Mac at home is never there, and every
/// try would keep the phone's radio awake.
pub fn is_mobile(to: SocketAddr) -> bool {
    // Nothing is sent: this only asks the system which of our addresses it would use.
    let from = UdpSocket::bind(if to.is_ipv6() { "[::]:0" } else { "0.0.0.0:0" })
        .and_then(|s| s.connect(to).and_then(|()| s.local_addr()));
    from.is_ok_and(|a| interface_with(a.ip()).is_some_and(|n| is_mobile_name(&n)))
}

/// The device that leads out of this network. Only the Mac asks.
pub fn gateway() -> Option<IpAddr> {
    if !cfg!(target_os = "macos") {
        return None;
    }
    let said = std::process::Command::new("/sbin/route").args(["-n", "get", "default"]).output();
    gateway_in(&String::from_utf8_lossy(&said.ok()?.stdout))
}

fn gateway_in(said: &str) -> Option<IpAddr> {
    said.lines().find_map(|l| l.trim().strip_prefix("gateway:"))?.trim().parse().ok()
}

/// What the makers of modems call their interfaces. Others are given the benefit of the doubt.
fn is_mobile_name(name: &str) -> bool {
    let name = name.strip_prefix("v4-").unwrap_or(name);
    ["rmnet", "rev_rmnet", "ccmni", "pdp", "wwan", "seth", "clat"]
        .iter()
        .any(|m| name.starts_with(m))
}

fn interface_with(ip: IpAddr) -> Option<String> {
    let mut first = std::ptr::null_mut();
    // SAFETY: `first` receives a list that is only read until it is freed below.
    if unsafe { libc::getifaddrs(&raw mut first) } != 0 {
        return None;
    }
    let (mut next, mut found) = (first, None);
    while !next.is_null() && found.is_none() {
        // SAFETY: `next` is an entry of the list, which is freed only after the loop.
        let entry = unsafe { &*next };
        next = entry.ifa_next;
        if entry.ifa_addr.is_null() {
            continue;
        }
        // SAFETY: the family says which kind of address the pointer leads to; it may be unaligned.
        let its = unsafe {
            match i32::from((*entry.ifa_addr).sa_family) {
                libc::AF_INET => {
                    let a = entry.ifa_addr.cast::<libc::sockaddr_in>().read_unaligned();
                    IpAddr::from(a.sin_addr.s_addr.to_ne_bytes())
                }
                libc::AF_INET6 => {
                    let a = entry.ifa_addr.cast::<libc::sockaddr_in6>().read_unaligned();
                    IpAddr::from(a.sin6_addr.s6_addr)
                }
                _ => continue,
            }
        };
        if its == ip {
            // SAFETY: every entry has a name that ends with a zero.
            let name = unsafe { CStr::from_ptr(entry.ifa_name) };
            found = Some(name.to_string_lossy().into_owned());
        }
    }
    // SAFETY: the list came from `getifaddrs` and nothing refers to it any more.
    unsafe { libc::freeifaddrs(first) };
    found
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_mobile_network_is_avoided() {
        for n in ["rmnet_data7", "v4-rmnet_data2", "ccmni0", "pdp_ip0", "wwan0"] {
            assert!(is_mobile_name(n), "{n}");
        }
        for n in ["wlan0", "swlan0", "ap0", "eth0", "rndis0", "tun0", "wg0", "lo", "en0", "bt-pan"]
        {
            assert!(!is_mobile_name(n), "{n}");
        }
        let here = IpAddr::from([127, 0, 0, 1]);
        assert!(interface_with(here).is_some_and(|n| n.starts_with("lo")));
        assert!(!is_mobile(SocketAddr::new(here, 1)));
    }

    #[test]
    fn the_gateway_is_read_from_what_route_says() {
        let said = "   route to: default\ndestination: default\n    gateway: 10.41.7.93\n  interface: en0\n";
        assert_eq!(gateway_in(said), Some(IpAddr::from([10, 41, 7, 93])));
        assert_eq!(gateway_in("    gateway: link#14\n"), None);
        assert_eq!(gateway_in("route: writing to routing socket: not in table"), None);
    }
}
