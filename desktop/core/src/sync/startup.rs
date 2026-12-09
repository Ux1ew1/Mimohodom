//! Сигнал телефонам о запуске сервера. Сам обмен по-прежнему начинает телефон.

use std::net::{Ipv4Addr, UdpSocket};
use std::sync::Arc;

use crate::app::App;
use crate::store::now_ms;

use super::crypto::{derive_key, seal};

const PORT: u16 = 47617;

pub(crate) fn announce(app: &Arc<App>) {
    let port = *app.sync.port.lock().unwrap();
    if port == 0 {
        return;
    }
    let (device, peers) = {
        let store = app.store.lock().unwrap();
        let (Ok((device, _)), Ok(peers)) = (store.device(), store.peers()) else {
            return;
        };
        (device, peers)
    };
    if peers.is_empty() {
        return;
    }
    let Ok(socket) = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0)) else {
        return;
    };
    if socket.set_broadcast(true).is_err() {
        return;
    }
    let ts = now_ms();
    for peer in peers {
        let data = packet(&device, &peer.device, &peer.secret, ts, port);
        let _ = socket.send_to(&data, (Ipv4Addr::BROADCAST, PORT));
    }
}

fn packet(sender: &str, receiver: &str, secret: &[u8], ts: i64, port: u16) -> Vec<u8> {
    let aad = format!("startup|{sender}|{receiver}");
    let mut payload = [0; 10];
    payload[..8].copy_from_slice(&ts.to_be_bytes());
    payload[8..].copy_from_slice(&port.to_be_bytes());
    let mut packet = sender.as_bytes().to_vec();
    packet.extend(seal(&derive_key(secret), aad.as_bytes(), &payload));
    packet
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sync::crypto::open;

    #[test]
    fn startup_packet_matches_android_layout() {
        let sender = "0123456789abcdef0123456789abcdef";
        let receiver = "fedcba9876543210fedcba9876543210";
        let secret: Vec<u8> = (0..16).collect();
        let data = packet(sender, receiver, &secret, 1_900_000_000_000, 47616);
        assert_eq!(data.len(), 70);
        assert_eq!(&data[..32], sender.as_bytes());
        let plain = open(
            &derive_key(&secret),
            b"startup|0123456789abcdef0123456789abcdef|fedcba9876543210fedcba9876543210",
            &data[32..],
        ).unwrap();
        assert_eq!(plain, [0, 0, 1, 186, 96, 211, 56, 0, 186, 0]);
    }
}
