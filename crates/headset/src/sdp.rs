// crates/headset/src/sdp.rs
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
//! Service discovery: says that this is a hands-free unit, and finds the phone's side of it.

/// The RFCOMM channel our own service answers on.
pub const OURS: u8 = 1;
/// Echo cancelling, caller's number, choice of codec, the better narrow-band link.
pub const FEATURES: u16 = 1 | 1 << 2 | 1 << 7 | 1 << 9;

fn seq(parts: &[&[u8]]) -> Vec<u8> {
    let body = parts.concat();
    let mut out = vec![0x35, body.len() as u8];
    out.extend(body);
    out
}

fn uuid(id: u16) -> [u8; 3] {
    [0x19, (id >> 8) as u8, id as u8]
}

/// The one record: attribute numbers with their values, in rising order.
fn record() -> Vec<(u16, Vec<u8>)> {
    // What the phone reads here differs by one bit from what is said over the link itself.
    let features = (FEATURES & 0x1f | 1 << 5).to_be_bytes();
    vec![
        (0x0000, vec![0x0a, 0, 1, 0, 0]),
        (0x0001, seq(&[&uuid(0x111e), &uuid(0x1203)])),
        (0x0004, seq(&[&seq(&[&uuid(0x0100)]), &seq(&[&uuid(0x0003), &[0x08, OURS]])])),
        (0x0005, seq(&[&uuid(0x1002)])),
        (0x0009, seq(&[&seq(&[&uuid(0x111e), &[0x09, 0x01, 0x08]])])),
        (0x0100, [&[0x25, 8][..], b"AnyPhone"].concat()),
        (0x0311, vec![0x09, features[0], features[1]]),
    ]
}

/// One element: its type, its content, what follows it.
fn element(d: &[u8]) -> Option<(u8, &[u8], &[u8])> {
    let (&head, rest) = d.split_first()?;
    let (len, rest) = match head & 7 {
        _ if head >> 3 == 0 => (0, rest),
        n @ 0..=4 => (1usize << n, rest),
        5 => (usize::from(*rest.first()?), rest.get(1..)?),
        6 => (usize::from(u16::from_be_bytes(rest.get(..2)?.try_into().ok()?)), rest.get(2..)?),
        _ => return None,
    };
    Some((head >> 3, rest.get(..len)?, rest.get(len..)?))
}

fn children(mut d: &[u8]) -> Vec<(u8, &[u8])> {
    let mut all = Vec::new();
    while let Some((kind, body, rest)) = element(d) {
        all.push((kind, body));
        d = rest;
    }
    all
}

/// 16-bit names also come in their long form.
fn short(body: &[u8]) -> Option<u16> {
    match body.len() {
        2 => Some(u16::from_be_bytes([body[0], body[1]])),
        4 | 16 => Some(u16::from_be_bytes([body[2], body[3]])),
        _ => None,
    }
}

/// The answer to one request, or `None` for something that is not one.
pub fn answer(request: &[u8]) -> Option<Vec<u8>> {
    let (kind, id, body) = (*request.first()?, request.get(1..3)?, request.get(5..)?);
    let reply = |kind: u8, body: Vec<u8>| {
        Some([&[kind, id[0], id[1]][..], &(body.len() as u16).to_be_bytes(), &body].concat())
    };
    let known = |wanted: &[u8]| {
        let have = [0x111e, 0x1203, 0x0100, 0x0003, 0x1002];
        children(wanted).iter().all(|(_, u)| short(u).is_some_and(|u| have.contains(&u)))
    };
    let pick = |ids: &[u8]| {
        let wanted = children(ids);
        let parts: Vec<Vec<u8>> = record()
            .into_iter()
            .filter(|(n, _)| {
                wanted.iter().any(|(_, w)| match w.len() {
                    2 => u16::from_be_bytes([w[0], w[1]]) == *n,
                    4 => (u16::from_be_bytes([w[0], w[1]])..=u16::from_be_bytes([w[2], w[3]]))
                        .contains(n),
                    _ => false,
                })
            })
            .flat_map(|(n, v)| [vec![0x09, (n >> 8) as u8, n as u8], v])
            .collect();
        seq(&parts.iter().map(Vec::as_slice).collect::<Vec<_>>())
    };
    let list = |l: Vec<u8>| [&(l.len() as u16).to_be_bytes()[..], &l, &[0]].concat();
    match kind {
        0x02 => {
            let (_, wanted, _) = element(body)?;
            reply(
                0x03,
                if known(wanted) { vec![0, 1, 0, 1, 0, 1, 0, 0, 0] } else { vec![0, 0, 0, 0, 0] },
            )
        }
        0x04 => {
            let (_, ids, _) = element(body.get(6..)?)?;
            reply(0x05, list(pick(ids)))
        }
        0x06 => {
            let (_, wanted, rest) = element(body)?;
            let (_, ids, _) = element(rest.get(2..)?)?;
            reply(0x07, list(if known(wanted) { seq(&[&pick(ids)]) } else { seq(&[]) }))
        }
        _ => None,
    }
}

/// Asks where the phone's side of hands-free answers.
pub fn question(more: &[u8]) -> Vec<u8> {
    let body = [
        &seq(&[&uuid(0x111f)])[..],
        &[0x03, 0xf0],
        &seq(&[&[0x09, 0x00, 0x04]]),
        &[more.len() as u8],
        more,
    ]
    .concat();
    [&[0x06, 0, 1][..], &(body.len() as u16).to_be_bytes(), &body].concat()
}

/// One part of the answer, and what to ask for the next part with.
pub fn part(reply: &[u8]) -> Option<(&[u8], &[u8])> {
    let body = reply.get(5..).filter(|_| reply[0] == 0x07)?;
    let n = usize::from(u16::from_be_bytes(body.get(..2)?.try_into().ok()?));
    let more = body.get(2 + n..)?;
    Some((body.get(2..2 + n)?, more.get(1..1 + usize::from(*more.first()?))?))
}

/// The channel in a whole answer: the number that follows the name of RFCOMM.
pub fn channel(d: &[u8]) -> Option<u8> {
    let parts = children(d);
    if let [(3, name), (1, number)] = parts[..] {
        return (short(name) == Some(3)).then(|| *number.first().unwrap_or(&0));
    }
    parts.iter().filter(|(kind, _)| *kind == 6).find_map(|(_, body)| channel(body))
}

#[cfg(test)]
#[allow(clippy::expect_used)]
mod tests {
    use super::*;

    #[test]
    fn our_own_record_can_be_found_and_read() {
        let mut ask = question(&[]);
        ask[8..10].copy_from_slice(&[0x11, 0x1e]);
        let said = answer(&ask).expect("an answer");
        let (body, more) = part(&said).expect("a whole one");
        assert_eq!((channel(body), more.len()), (Some(OURS), 0));
        let nothing = answer(&question(&[])).expect("an answer");
        assert_eq!(channel(part(&nothing).expect("whole").0), None);
    }

    #[test]
    fn nonsense_is_not_answered() {
        for d in [&[][..], &[6], &[6, 0, 0, 0, 9, 0x35, 200, 1], &[2, 0, 1, 0, 0], &[9; 40]] {
            assert!(answer(d).is_none());
        }
    }
}
