//! Transport abstraction layer decoupled from the audio engine.
//!
//! Implements:
//! - Unified `TransportConnection` async trait over PHM1 wire frames
//! - USB network interface detection (RNDIS / CDC-NCM / USB gadget) without ADB default
//! - Optional explicit ADB tunnel fallback helper
//! - Wi-Fi & mobile hotspot TCP/UDP transport
//! - Bluetooth RFCOMM SPP capability probing & profile constraint reporting
//! - Priority-based `TransportManager` (`USB -> Wi-Fi -> Bluetooth`) with manual override & fallback

use async_trait::async_trait;
use bytes::BytesMut;
use phonemic_protocol::{ProtocolError, TransportKind, WireFrame, HEADER_LEN};
use serde::{Deserialize, Serialize};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::process::Command;
use thiserror::Error;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream, UdpSocket};

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),

    #[error("connection closed by peer")]
    Closed,

    #[error("transport unavailable: {0}")]
    Unavailable(String),

    #[error("invalid address '{0}': {1}")]
    InvalidAddress(String, String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TransportCapability {
    pub kind: TransportKind,
    pub available: bool,
    pub active_interfaces: Vec<String>,
    pub priority_rank: u8,
    pub notes: String,
}

#[async_trait]
pub trait TransportConnection: Send + Sync {
    fn kind(&self) -> TransportKind;
    fn peer_label(&self) -> String;
    async fn send_frame(&mut self, frame: &WireFrame) -> Result<(), TransportError>;
    async fn recv_frame(&mut self) -> Result<WireFrame, TransportError>;
    async fn close(&mut self) -> Result<(), TransportError>;
}

/// Framed PHM1 TCP transport used by Wi-Fi and USB RNDIS/CDC-NCM channels.
pub struct TcpFrameTransport {
    kind: TransportKind,
    stream: TcpStream,
    peer: SocketAddr,
    read_buf: BytesMut,
}

impl TcpFrameTransport {
    pub fn from_stream(kind: TransportKind, stream: TcpStream, peer: SocketAddr) -> Self {
        let _ = stream.set_nodelay(true);
        Self {
            kind,
            stream,
            peer,
            read_buf: BytesMut::with_capacity(16 * 1024),
        }
    }

    pub async fn connect(kind: TransportKind, addr: SocketAddr) -> Result<Self, TransportError> {
        let stream = TcpStream::connect(addr).await?;
        Ok(Self::from_stream(kind, stream, addr))
    }
}

#[async_trait]
impl TransportConnection for TcpFrameTransport {
    fn kind(&self) -> TransportKind {
        self.kind
    }

    fn peer_label(&self) -> String {
        self.peer.to_string()
    }

    async fn send_frame(&mut self, frame: &WireFrame) -> Result<(), TransportError> {
        let encoded = frame.encode()?;
        self.stream.write_all(&encoded).await?;
        self.stream.flush().await?;
        Ok(())
    }

    async fn recv_frame(&mut self) -> Result<WireFrame, TransportError> {
        loop {
            if self.read_buf.len() >= HEADER_LEN {
                match WireFrame::decode(&self.read_buf) {
                    Ok((frame, consumed)) => {
                        let _ = self.read_buf.split_to(consumed);
                        return Ok(frame);
                    }
                    Err(ProtocolError::Truncated { .. }) => {}
                    Err(e) => return Err(TransportError::Protocol(e)),
                }
            }

            let n = self.stream.read_buf(&mut self.read_buf).await?;
            if n == 0 {
                return Err(TransportError::Closed);
            }
        }
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        self.stream.shutdown().await?;
        Ok(())
    }
}

/// Low-latency UDP datagram transport for encrypted PHM1 audio frames over Wi-Fi/USB-net.
pub struct UdpFrameTransport {
    kind: TransportKind,
    socket: UdpSocket,
    peer: SocketAddr,
}

impl UdpFrameTransport {
    pub async fn bind_and_connect(
        kind: TransportKind,
        bind_addr: SocketAddr,
        peer: SocketAddr,
    ) -> Result<Self, TransportError> {
        let socket = UdpSocket::bind(bind_addr).await?;
        socket.connect(peer).await?;
        Ok(Self { kind, socket, peer })
    }

    pub fn from_bound(kind: TransportKind, socket: UdpSocket, peer: SocketAddr) -> Self {
        Self { kind, socket, peer }
    }
}

#[async_trait]
impl TransportConnection for UdpFrameTransport {
    fn kind(&self) -> TransportKind {
        self.kind
    }

    fn peer_label(&self) -> String {
        self.peer.to_string()
    }

    async fn send_frame(&mut self, frame: &WireFrame) -> Result<(), TransportError> {
        let encoded = frame.encode()?;
        self.socket.send(&encoded).await?;
        Ok(())
    }

    async fn recv_frame(&mut self) -> Result<WireFrame, TransportError> {
        let mut buf = vec![0u8; 65_535];
        let n = self.socket.recv(&mut buf).await?;
        if n == 0 {
            return Err(TransportError::Closed);
        }
        let (frame, _) = WireFrame::decode(&buf[..n])?;
        Ok(frame)
    }

    async fn close(&mut self) -> Result<(), TransportError> {
        Ok(())
    }
}

/// TCP listener accepting incoming Android sender connections over USB networking or Wi-Fi.
pub struct ReceiverListener {
    listener: TcpListener,
}

impl ReceiverListener {
    pub async fn bind(addr: SocketAddr) -> Result<Self, TransportError> {
        let listener = TcpListener::bind(addr).await?;
        Ok(Self { listener })
    }

    pub fn local_addr(&self) -> Result<SocketAddr, TransportError> {
        Ok(self.listener.local_addr()?)
    }

    pub async fn accept(&self) -> Result<(TcpFrameTransport, SocketAddr), TransportError> {
        let (stream, peer) = self.listener.accept().await?;
        let kind = classify_peer_transport(peer.ip());
        Ok((TcpFrameTransport::from_stream(kind, stream, peer), peer))
    }
}

/// Heuristic transport classification based on peer interface/subnet characteristics.
pub fn classify_peer_transport(ip: IpAddr) -> TransportKind {
    match ip {
        IpAddr::V4(v4) => {
            let octets = v4.octets();
            // Android USB RNDIS/NCM tethering commonly uses 192.168.42.x or link-local 169.254.x.x
            // Loopback 127.0.0.1 may represent an explicit ADB tunnel or local test.
            if (octets[0] == 192 && octets[1] == 168 && octets[2] == 42)
                || (octets[0] == 169 && octets[1] == 254)
                || v4.is_loopback()
            {
                TransportKind::Usb
            } else {
                TransportKind::Wifi
            }
        }
        IpAddr::V6(v6) if v6.is_loopback() => TransportKind::Usb,
        IpAddr::V6(_) => TransportKind::Wifi,
    }
}

/// Detect USB networking interfaces (RNDIS, CDC-NCM, USB gadget) without requiring ADB.
pub fn detect_usb_network_interfaces() -> Vec<String> {
    let mut found = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Ok(entries) = std::fs::read_dir("/sys/class/net") {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().to_string();
                let uevent_path = entry.path().join("device/uevent");
                let is_usb_driver = std::fs::read_to_string(&uevent_path)
                    .map(|s| {
                        let lower = s.to_lowercase();
                        lower.contains("rndis")
                            || lower.contains("cdc_ncm")
                            || lower.contains("cdc_ether")
                            || lower.contains("usb")
                    })
                    .unwrap_or(false);
                if is_usb_driver || name.starts_with("usb") || name.contains("enp0s20u") {
                    found.push(name);
                }
            }
        }
    }
    found.sort();
    found
}

/// Detect Wi-Fi or local LAN interfaces (including hotspot subnets).
pub fn detect_wifi_interfaces() -> Vec<String> {
    let mut found = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Ok(entries) = std::fs::read_dir("/sys/class/net") {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().to_string();
                let wireless_dir = entry.path().join("wireless");
                if wireless_dir.exists() || name.starts_with("wl") {
                    found.push(name);
                }
            }
        }
    }
    found.sort();
    found
}

/// Detect Bluetooth HCI adapters on Linux (for custom RFCOMM SPP data streaming, NOT HFP/HSP).
pub fn detect_bluetooth_adapters() -> Vec<String> {
    let mut found = Vec::new();
    #[cfg(target_os = "linux")]
    {
        if let Ok(entries) = std::fs::read_dir("/sys/class/bluetooth") {
            for entry in entries.flatten() {
                let name = entry.file_name().to_string_lossy().to_string();
                if name.starts_with("hci") {
                    found.push(name);
                }
            }
        }
    }
    found.sort();
    found
}

/// Optional non-default ADB reverse/forward helper if USB networking is disabled on a phone.
pub fn check_adb_available() -> bool {
    Command::new("adb")
        .arg("version")
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

/// Coordinates transport priority (`USB -> Wi-Fi -> Bluetooth`), manual selection, and fallback.
#[derive(Debug, Clone)]
pub struct TransportManager {
    priority: Vec<TransportKind>,
    manual_override: Option<TransportKind>,
    auto_fallback: bool,
    bluetooth_enabled: bool,
}

impl TransportManager {
    pub fn new(
        priority: Vec<TransportKind>,
        manual_override: Option<TransportKind>,
        auto_fallback: bool,
        bluetooth_enabled: bool,
    ) -> Self {
        Self {
            priority,
            manual_override,
            auto_fallback,
            bluetooth_enabled,
        }
    }

    pub fn set_manual_override(&mut self, kind: Option<TransportKind>) {
        self.manual_override = kind;
    }

    pub fn manual_override(&self) -> Option<TransportKind> {
        self.manual_override
    }

    pub fn probe_capabilities(&self) -> Vec<TransportCapability> {
        let usb_ifaces = detect_usb_network_interfaces();
        let wifi_ifaces = detect_wifi_interfaces();
        let bt_ifaces = detect_bluetooth_adapters();

        let mut caps = Vec::new();
        for (idx, &kind) in self.priority.iter().enumerate() {
            let cap = match kind {
                TransportKind::Usb => TransportCapability {
                    kind,
                    available: !usb_ifaces.is_empty(),
                    active_interfaces: usb_ifaces.clone(),
                    priority_rank: (idx + 1) as u8,
                    notes:
                        "USB networking (RNDIS/CDC-NCM/USB-C tethering); no ADB required by default"
                            .to_string(),
                },
                TransportKind::Wifi => TransportCapability {
                    kind,
                    available: true, // Local IPv4/IPv6 socket stack is always inspectable
                    active_interfaces: wifi_ifaces.clone(),
                    priority_rank: (idx + 1) as u8,
                    notes: "Local LAN / mobile hotspot TCP+UDP encrypted PHM1 transport"
                        .to_string(),
                },
                TransportKind::Bluetooth => TransportCapability {
                    kind,
                    available: false,
                    active_interfaces: bt_ifaces.clone(),
                    priority_rank: (idx + 1) as u8,
                    notes: if !self.bluetooth_enabled {
                        "Unsupported: Bluetooth disabled in config and desktop RFCOMM SPP listener is not implemented".to_string()
                    } else if bt_ifaces.is_empty() {
                        "Unsupported: no Bluetooth adapter detected and desktop RFCOMM SPP listener is not implemented".to_string()
                    } else {
                        "Unsupported: desktop RFCOMM SPP listener is not implemented yet (HFP/A2DP cannot expose a virtual mic); use USB or Wi-Fi".to_string()
                    },
                },
            };
            caps.push(cap);
        }
        caps
    }

    /// Choose the highest-priority available transport, respecting manual override.
    pub fn select_best(&self) -> Option<TransportKind> {
        let caps = self.probe_capabilities();
        if let Some(manual) = self.manual_override {
            let found = caps.iter().find(|c| c.kind == manual);
            if found.map(|c| c.available).unwrap_or(false) || !self.auto_fallback {
                return Some(manual);
            }
        }
        caps.into_iter().find(|c| c.available).map(|c| c.kind)
    }
}

pub fn default_wifi_bind_addr(port: u16) -> SocketAddr {
    SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port)
}

#[cfg(test)]
mod tests {
    use super::*;
    use bytes::Bytes;
    use phonemic_protocol::{
        ControlMessage, FrameHeader, Heartbeat, ProtocolVersion, FLAG_CONTROL,
    };

    #[tokio::test]
    async fn tcp_frame_transport_roundtrip() {
        let listener = ReceiverListener::bind("127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();

        let server_task = tokio::spawn(async move {
            let (mut conn, _) = listener.accept().await.unwrap();
            let frame = conn.recv_frame().await.unwrap();
            conn.send_frame(&frame).await.unwrap();
            conn.close().await.unwrap();
        });

        let mut client = TcpFrameTransport::connect(TransportKind::Wifi, addr)
            .await
            .unwrap();
        let msg = ControlMessage::Heartbeat(Heartbeat {
            sent_at_us: 100,
            buffer_fill_ms: 20,
            packets_received: 1,
            packets_lost: 0,
        });
        let payload = msg.to_json_bytes().unwrap();
        let out_frame = WireFrame {
            header: FrameHeader {
                version: ProtocolVersion::default(),
                flags: FLAG_CONTROL,
                msg_type: msg.message_type(),
                sequence: 1,
                timestamp_us: 100,
                payload_len: payload.len() as u32,
            },
            payload,
        };
        client.send_frame(&out_frame).await.unwrap();
        let echoed = client.recv_frame().await.unwrap();
        assert_eq!(echoed, out_frame);
        let _ = client.close().await;
        server_task.await.unwrap();
    }

    #[test]
    fn transport_priority_and_classification() {
        assert_eq!(
            classify_peer_transport("192.168.42.129".parse().unwrap()),
            TransportKind::Usb
        );
        assert_eq!(
            classify_peer_transport("192.168.1.50".parse().unwrap()),
            TransportKind::Wifi
        );

        let mut mgr = TransportManager::new(
            vec![
                TransportKind::Usb,
                TransportKind::Wifi,
                TransportKind::Bluetooth,
            ],
            None,
            true,
            true,
        );
        // On environments without USB net interfaces, fallback lands on Wifi.
        let selected = mgr.select_best();
        assert!(selected == Some(TransportKind::Usb) || selected == Some(TransportKind::Wifi));

        mgr.set_manual_override(Some(TransportKind::Bluetooth));
        assert_eq!(mgr.manual_override(), Some(TransportKind::Bluetooth));
        let bt_cap = mgr
            .probe_capabilities()
            .into_iter()
            .find(|c| c.kind == TransportKind::Bluetooth)
            .unwrap();
        assert!(!bt_cap.available);
        assert!(bt_cap.notes.contains("Unsupported"));
    }

    #[test]
    fn udp_frame_transport_compiles_and_constructs() {
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            let s1 = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let a1 = s1.local_addr().unwrap();
            let mut t2 = UdpFrameTransport::bind_and_connect(
                TransportKind::Wifi,
                "127.0.0.1:0".parse().unwrap(),
                a1,
            )
            .await
            .unwrap();
            let a2 = t2.socket.local_addr().unwrap();
            s1.connect(a2).await.unwrap();
            let mut t1 = UdpFrameTransport::from_bound(TransportKind::Wifi, s1, a2);

            let frame = WireFrame {
                header: FrameHeader {
                    version: ProtocolVersion::default(),
                    flags: FLAG_CONTROL,
                    msg_type: phonemic_protocol::MessageType::Disconnect,
                    sequence: 9,
                    timestamp_us: 90,
                    payload_len: 2,
                },
                payload: Bytes::from_static(b"{}"),
            };
            t2.send_frame(&frame).await.unwrap();
            let rx = t1.recv_frame().await.unwrap();
            assert_eq!(rx.header.sequence, 9);
        });
    }
}
