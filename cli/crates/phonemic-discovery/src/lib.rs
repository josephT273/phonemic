//! Local network discovery for PhoneMic Android senders (`com.t273.mic`)
//! and PhoneMic Desktop receivers using UDP broadcast beacons/probes.

use phonemic_protocol::{
    ControlMessage, DiscoveryBeacon, DiscoveryResponse, FrameHeader, MessageType, ProtocolError,
    ProtocolVersion, TransportKind, WireFrame, ANDROID_APP_ID, FLAG_CONTROL,
};
use serde::{Deserialize, Serialize};
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::time::Duration;
use thiserror::Error;
use tokio::net::UdpSocket;
use uuid::Uuid;

#[derive(Debug, Error)]
pub enum DiscoveryError {
    #[error("network I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub device_id: Uuid,
    pub device_name: String,
    pub address: SocketAddr,
    pub listen_port: u16,
    pub transports: Vec<TransportKind>,
    pub identity_pubkey_hex: String,
    pub app_id: String,
}

pub fn create_reusable_udp_socket(bind_addr: SocketAddr) -> Result<UdpSocket, DiscoveryError> {
    let domain = match bind_addr {
        SocketAddr::V4(_) => Domain::IPV4,
        SocketAddr::V6(_) => Domain::IPV6,
    };
    let sock = Socket::new(domain, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    sock.set_broadcast(true)?;
    sock.set_nonblocking(true)?;
    sock.bind(&bind_addr.into())?;
    let std_sock: std::net::UdpSocket = sock.into();
    Ok(UdpSocket::from_std(std_sock)?)
}

/// Broadcast a receiver discovery response or probe and collect PhoneMic Android beacons
/// within `timeout`.
pub async fn discover_devices(
    discovery_port: u16,
    timeout: Duration,
    receiver_response: &DiscoveryResponse,
) -> Result<Vec<DiscoveredDevice>, DiscoveryError> {
    let socket = create_reusable_udp_socket(SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0))?;

    let msg = ControlMessage::DiscoveryResponse(receiver_response.clone());
    let payload = msg.to_json_bytes()?;
    let probe = WireFrame {
        header: FrameHeader {
            version: ProtocolVersion::default(),
            flags: FLAG_CONTROL,
            msg_type: MessageType::DiscoveryResponse,
            sequence: 1,
            timestamp_us: 0,
            payload_len: payload.len() as u32,
        },
        payload,
    }
    .encode()?;

    let broadcast_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::BROADCAST), discovery_port);
    let _ = socket.send_to(&probe, broadcast_addr).await;

    // Also probe loopback for local USB/ADB-tunneled or test beacons.
    let loopback_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), discovery_port);
    let _ = socket.send_to(&probe, loopback_addr).await;

    let mut found: HashMap<Uuid, DiscoveredDevice> = HashMap::new();
    let deadline = tokio::time::Instant::now() + timeout;
    let mut buf = vec![0u8; 8192];

    loop {
        let now = tokio::time::Instant::now();
        if now >= deadline {
            break;
        }
        let remaining = deadline - now;
        match tokio::time::timeout(remaining, socket.recv_from(&mut buf)).await {
            Ok(Ok((n, src))) => {
                if let Ok((frame, _)) = WireFrame::decode(&buf[..n]) {
                    if let Ok(ControlMessage::DiscoveryBeacon(beacon)) =
                        ControlMessage::from_json_bytes(&frame.payload)
                    {
                        if beacon.app_id == ANDROID_APP_ID {
                            found.insert(
                                beacon.device_id,
                                DiscoveredDevice {
                                    device_id: beacon.device_id,
                                    device_name: beacon.device_name,
                                    address: SocketAddr::new(src.ip(), beacon.listen_port),
                                    listen_port: beacon.listen_port,
                                    transports: beacon.supported_transports,
                                    identity_pubkey_hex: beacon.identity_pubkey_hex,
                                    app_id: beacon.app_id,
                                },
                            );
                        }
                    }
                }
            }
            Ok(Err(_)) => break,
            Err(_) => break,
        }
    }

    let mut list: Vec<_> = found.into_values().collect();
    list.sort_by(|a, b| a.device_name.cmp(&b.device_name));
    Ok(list)
}

/// Listen for Android `DiscoveryBeacon` UDP packets and reply with `DiscoveryResponse`.
pub async fn run_discovery_responder(
    discovery_port: u16,
    response: DiscoveryResponse,
    mut shutdown: tokio::sync::watch::Receiver<bool>,
) -> Result<(), DiscoveryError> {
    let bind_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), discovery_port);
    let socket = create_reusable_udp_socket(bind_addr)?;
    let mut buf = vec![0u8; 8192];

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    break;
                }
            }
            res = socket.recv_from(&mut buf) => {
                let (n, src) = res?;
                if let Ok((frame, _)) = WireFrame::decode(&buf[..n]) {
                    if let Ok(ControlMessage::DiscoveryBeacon(beacon)) = ControlMessage::from_json_bytes(&frame.payload) {
                        if beacon.app_id == ANDROID_APP_ID {
                            let msg = ControlMessage::DiscoveryResponse(response.clone());
                            if let Ok(payload) = msg.to_json_bytes() {
                                let reply = WireFrame {
                                    header: FrameHeader {
                                        version: ProtocolVersion::default(),
                                        flags: FLAG_CONTROL,
                                        msg_type: MessageType::DiscoveryResponse,
                                        sequence: 1,
                                        timestamp_us: 0,
                                        payload_len: payload.len() as u32,
                                    },
                                    payload,
                                };
                                if let Ok(encoded) = reply.encode() {
                                    let _ = socket.send_to(&encoded, src).await;
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    Ok(())
}

pub fn encode_beacon(beacon: &DiscoveryBeacon) -> Result<bytes::Bytes, DiscoveryError> {
    let msg = ControlMessage::DiscoveryBeacon(beacon.clone());
    let payload = msg.to_json_bytes()?;
    Ok(WireFrame {
        header: FrameHeader {
            version: ProtocolVersion::default(),
            flags: FLAG_CONTROL,
            msg_type: MessageType::DiscoveryBeacon,
            sequence: 1,
            timestamp_us: 0,
            payload_len: payload.len() as u32,
        },
        payload,
    }
    .encode()?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn discovery_responder_replies_to_android_beacon() {
        let sock = create_reusable_udp_socket("127.0.0.1:0".parse().unwrap()).unwrap();
        let port = sock.local_addr().unwrap().port();
        drop(sock);

        let (tx, rx) = tokio::sync::watch::channel(false);
        let resp = DiscoveryResponse {
            version: ProtocolVersion::default(),
            receiver_id: Uuid::new_v4(),
            receiver_name: "arch-workstation".into(),
            os_family: "linux".into(),
            listen_port: 47700,
            supported_transports: vec![TransportKind::Usb, TransportKind::Wifi],
            identity_pubkey_hex: "aa".repeat(32),
            requires_pairing: true,
        };

        let server = tokio::spawn(run_discovery_responder(port, resp.clone(), rx));
        tokio::time::sleep(Duration::from_millis(30)).await;

        let client = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let beacon = DiscoveryBeacon {
            version: ProtocolVersion::default(),
            device_id: Uuid::new_v4(),
            device_name: "Pixel-8".into(),
            app_id: ANDROID_APP_ID.into(),
            listen_port: 47700,
            supported_transports: vec![TransportKind::Wifi],
            identity_pubkey_hex: "bb".repeat(32),
        };
        let bytes = encode_beacon(&beacon).unwrap();
        client
            .send_to(
                &bytes,
                SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port),
            )
            .await
            .unwrap();

        let mut buf = vec![0u8; 4096];
        let (n, _) = tokio::time::timeout(Duration::from_secs(1), client.recv_from(&mut buf))
            .await
            .unwrap()
            .unwrap();
        let (frame, _) = WireFrame::decode(&buf[..n]).unwrap();
        let decoded = ControlMessage::from_json_bytes(&frame.payload).unwrap();
        assert_eq!(decoded, ControlMessage::DiscoveryResponse(resp));

        let _ = tx.send(true);
        server.await.unwrap().unwrap();
    }
}
