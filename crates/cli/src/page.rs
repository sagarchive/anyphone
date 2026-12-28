// crates/cli/src/page.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! The page a phone's camera opens after scanning the pairing code: get the app, then pair.
//! Served only while pairing is open. The secret stays in the part after `#`, which browsers
//! never send.

use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

const PAGE: &str = include_str!("page.html");
const STEPS: &str = include_str!("steps.html");
const CLOSED: &str = "<section class=\"module\"><p>Open AnyPhone on the Mac, choose Add Phone, and scan the new code.</p></section>";

pub struct Page {
    pub name: String,
    pub apk: Option<PathBuf>,
    pub open: Box<dyn Fn() -> bool + Send + Sync>,
}

pub fn serve(listener: TcpListener, page: Page) -> io::Result<()> {
    let page = Arc::new(page);
    std::thread::Builder::new().name("anyphone-page".into()).spawn(move || {
        for stream in listener.incoming().flatten() {
            let page = page.clone();
            // A visitor that leaves early is of no interest.
            std::thread::spawn(move || drop(answer(&stream, &page)));
        }
    })?;
    Ok(())
}

fn answer(stream: &TcpStream, page: &Page) -> io::Result<()> {
    stream.set_read_timeout(Some(Duration::from_secs(5)))?;
    stream.set_write_timeout(Some(Duration::from_secs(30)))?;
    let mut reader = BufReader::new(stream.take(8192));
    let mut request = String::new();
    reader.read_line(&mut request)?;
    let mut line = String::new();
    while reader.read_line(&mut line)? > 2 {
        line.clear();
    }
    let path = request.strip_prefix("GET ").and_then(|r| r.split([' ', '?']).next());
    let mut out = stream;
    match path {
        Some("/regular.woff2") => {
            respond(&mut out, "200 OK", "font/woff2", include_bytes!("regular.woff2"))
        }
        Some("/bold.woff2") => {
            respond(&mut out, "200 OK", "font/woff2", include_bytes!("bold.woff2"))
        }
        Some(_) if !(page.open)() => {
            let html = PAGE.replace("{{title}}", "Pairing is closed").replace("{{steps}}", CLOSED);
            respond(&mut out, "410 Gone", "text/html; charset=utf-8", html.as_bytes())
        }
        Some("/") => {
            let hidden = if page.apk.is_some() { "" } else { "hidden" };
            let html = PAGE
                .replace("{{steps}}", &STEPS.replace("{{app}}", hidden))
                .replace("{{title}}", &format!("Connect this phone to {}", escape(&page.name)));
            respond(&mut out, "200 OK", "text/html; charset=utf-8", html.as_bytes())
        }
        Some("/anyphone.apk") => match &page.apk {
            Some(apk) => {
                let mut file = std::fs::File::open(apk)?;
                let size = file.metadata()?.len();
                write!(
                    out,
                    "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\n\
                     Content-Disposition: attachment; filename=\"AnyPhone.apk\"\r\n\
                     Content-Length: {size}\r\nConnection: close\r\n\r\n"
                )?;
                io::copy(&mut file, &mut out).map(drop)
            }
            None => respond(&mut out, "404 Not Found", "text/plain", b"No app here"),
        },
        _ => respond(&mut out, "404 Not Found", "text/plain", b"Not found"),
    }
}

fn respond(out: &mut impl Write, status: &str, kind: &str, body: &[u8]) -> io::Result<()> {
    write!(
        out,
        "HTTP/1.1 {status}\r\nContent-Type: {kind}\r\nContent-Length: {}\r\n\
         Cache-Control: no-store\r\nConnection: close\r\n\r\n",
        body.len()
    )?;
    out.write_all(body)
}

fn escape(s: &str) -> String {
    s.chars()
        .map(|c| match c {
            '&' => "&amp;".into(),
            '<' => "&lt;".into(),
            '>' => "&gt;".into(),
            '"' => "&quot;".into(),
            '\'' => "&#39;".into(),
            c => c.to_string(),
        })
        .collect()
}
