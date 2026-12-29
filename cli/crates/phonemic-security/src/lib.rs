//! Cryptographic identity, authenticated pairing, key exchange, AEAD session
//! encryption, and sliding-window replay protection for PhoneMic.

use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Key, Nonce};
use chrono::{DateTime, Utc};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use thiserror::Error;
use uuid::Uuid;
use x25519_dalek::{EphemeralSecret, PublicKey as X25519PublicKey};
use zeroize::{Zeroize, ZeroizeOnDrop};

#[derive(Debug, Error)]
pub enum SecurityError {
    #[error("invalid hex encoding: {0}")]
    InvalidHex(#[from] hex::FromHexError),

    #[error("invalid key material length (expected {expected}, got {actual})")]
    InvalidKeyLength { expected: usize, actual: usize },

    #[error("signature verification failed")]
    InvalidSignature,

    #[error("AEAD encryption/decryption failed")]
    AeadFailed,

    #[error("replay detected for sequence {0}")]
    ReplayDetected(u64),

    #[error("packet sequence {seq} too old (window floor {floor})")]
    StaleSequence { seq: u64, floor: u64 },

    #[error("device {0} is not paired or trusted")]
    UntrustedDevice(Uuid),

    #[error("storage I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("serialization error: {0}")]
    Json(#[from] serde_json::Error),
}

/// Long-term Ed25519 device/receiver identity keypair.
pub struct IdentityKeyPair {
    signing: SigningKey,
}

impl IdentityKeyPair {
    pub fn generate() -> Self {
        let mut rng = OsRng;
        let signing = SigningKey::generate(&mut rng);
        Self { signing }
    }

    pub fn from_secret_bytes(bytes: &[u8; 32]) -> Self {
        Self {
            signing: SigningKey::from_bytes(bytes),
        }
    }

    pub fn secret_bytes(&self) -> [u8; 32] {
        self.signing.to_bytes()
    }

    pub fn verifying_key(&self) -> VerifyingKey {
        self.signing.verifying_key()
    }

    pub fn public_key_hex(&self) -> String {
        hex::encode(self.signing.verifying_key().as_bytes())
    }

    pub fn sign(&self, message: &[u8]) -> Vec<u8> {
        self.signing.sign(message).to_bytes().to_vec()
    }

    pub fn sign_hex(&self, message: &[u8]) -> String {
        hex::encode(self.sign(message))
    }
}

pub fn verify_signature_hex(
    pubkey_hex: &str,
    message: &[u8],
    signature_hex: &str,
) -> Result<(), SecurityError> {
    let pk_bytes = hex::decode(pubkey_hex)?;
    let pk_arr: [u8; 32] =
        pk_bytes
            .try_into()
            .map_err(|v: Vec<u8>| SecurityError::InvalidKeyLength {
                expected: 32,
                actual: v.len(),
            })?;
    let verifying =
        VerifyingKey::from_bytes(&pk_arr).map_err(|_| SecurityError::InvalidSignature)?;

    let sig_bytes = hex::decode(signature_hex)?;
    let sig_arr: [u8; 64] =
        sig_bytes
            .try_into()
            .map_err(|v: Vec<u8>| SecurityError::InvalidKeyLength {
                expected: 64,
                actual: v.len(),
            })?;
    let sig = Signature::from_bytes(&sig_arr);
    verifying
        .verify(message, &sig)
        .map_err(|_| SecurityError::InvalidSignature)
}

pub fn random_bytes_32() -> [u8; 32] {
    let mut buf = [0u8; 32];
    OsRng.fill_bytes(&mut buf);
    buf
}

pub fn random_hex_32() -> String {
    hex::encode(random_bytes_32())
}

/// Ephemeral X25519 keypair for one session handshake.
pub struct EphemeralExchange {
    secret: EphemeralSecret,
    public: X25519PublicKey,
}

impl EphemeralExchange {
    pub fn new() -> Self {
        let secret = EphemeralSecret::random_from_rng(OsRng);
        let public = X25519PublicKey::from(&secret);
        Self { secret, public }
    }

    pub fn public_hex(&self) -> String {
        hex::encode(self.public.as_bytes())
    }

    pub fn complete(
        self,
        peer_public_hex: &str,
        client_nonce: &[u8],
        server_nonce: &[u8],
        receiver_is_server: bool,
    ) -> Result<SessionKeys, SecurityError> {
        let peer_bytes = hex::decode(peer_public_hex)?;
        let peer_arr: [u8; 32] =
            peer_bytes
                .try_into()
                .map_err(|v: Vec<u8>| SecurityError::InvalidKeyLength {
                    expected: 32,
                    actual: v.len(),
                })?;
        let peer_pub = X25519PublicKey::from(peer_arr);
        let shared = self.secret.diffie_hellman(&peer_pub);

        let mut salt = Vec::with_capacity(client_nonce.len() + server_nonce.len());
        salt.extend_from_slice(client_nonce);
        salt.extend_from_slice(server_nonce);

        let hk = Hkdf::<Sha256>::new(Some(&salt), shared.as_bytes());
        let mut c2s = [0u8; 32];
        let mut s2c = [0u8; 32];
        let mut sas_material = [0u8; 4];

        hk.expand(b"phonemic-v1-c2s-key", &mut c2s)
            .map_err(|_| SecurityError::AeadFailed)?;
        hk.expand(b"phonemic-v1-s2c-key", &mut s2c)
            .map_err(|_| SecurityError::AeadFailed)?;
        hk.expand(b"phonemic-v1-sas", &mut sas_material)
            .map_err(|_| SecurityError::AeadFailed)?;

        let sas_num = u32::from_be_bytes(sas_material) % 1_000_000;
        let sas_code = format!("{sas_num:06}");

        let (tx_key, rx_key) = if receiver_is_server {
            (s2c, c2s)
        } else {
            (c2s, s2c)
        };

        Ok(SessionKeys {
            tx_key,
            rx_key,
            sas_code,
        })
    }
}

impl Default for EphemeralExchange {
    fn default() -> Self {
        Self::new()
    }
}

#[derive(Zeroize, ZeroizeOnDrop)]
pub struct SessionKeys {
    pub tx_key: [u8; 32],
    pub rx_key: [u8; 32],
    #[zeroize(skip)]
    pub sas_code: String,
}

/// 128-packet sliding-window replay detector.
#[derive(Debug, Clone)]
pub struct ReplayWindow {
    highest_seq: u64,
    bitmap: u128,
    initialized: bool,
}

impl ReplayWindow {
    pub fn new() -> Self {
        Self {
            highest_seq: 0,
            bitmap: 0,
            initialized: false,
        }
    }

    /// Check whether `seq` is acceptable without mutating replay-window state.
    pub fn check(&self, seq: u64) -> Result<(), SecurityError> {
        if !self.initialized {
            return Ok(());
        }
        if seq <= self.highest_seq {
            let diff = self.highest_seq - seq;
            if diff >= 128 {
                return Err(SecurityError::StaleSequence {
                    seq,
                    floor: self.highest_seq.saturating_sub(127),
                });
            }
            let mask = 1u128 << diff;
            if (self.bitmap & mask) != 0 {
                return Err(SecurityError::ReplayDetected(seq));
            }
        }
        Ok(())
    }

    /// Record `seq` as accepted after authentication succeeds.
    pub fn accept(&mut self, seq: u64) {
        if !self.initialized {
            self.initialized = true;
            self.highest_seq = seq;
            self.bitmap = 1;
            return;
        }
        if seq > self.highest_seq {
            let shift = seq - self.highest_seq;
            if shift >= 128 {
                self.bitmap = 1;
            } else {
                self.bitmap = (self.bitmap << shift) | 1;
            }
            self.highest_seq = seq;
        } else {
            let diff = self.highest_seq - seq;
            if diff < 128 {
                self.bitmap |= 1u128 << diff;
            }
        }
    }

    pub fn check_and_accept(&mut self, seq: u64) -> Result<(), SecurityError> {
        self.check(seq)?;
        self.accept(seq);
        Ok(())
    }
}

impl Default for ReplayWindow {
    fn default() -> Self {
        Self::new()
    }
}

/// Stateful AEAD cipher context for an authenticated PhoneMic session.
pub struct SessionCipher {
    tx: ChaCha20Poly1305,
    rx: ChaCha20Poly1305,
    tx_direction_tag: [u8; 4],
    rx_direction_tag: [u8; 4],
    replay_window: ReplayWindow,
    pub sas_code: String,
}

impl SessionCipher {
    pub fn new(keys: &SessionKeys, receiver_is_server: bool) -> Self {
        let tx = ChaCha20Poly1305::new(Key::from_slice(&keys.tx_key));
        let rx = ChaCha20Poly1305::new(Key::from_slice(&keys.rx_key));
        let (tx_direction_tag, rx_direction_tag) = if receiver_is_server {
            (*b"S2C1", *b"C2S1")
        } else {
            (*b"C2S1", *b"S2C1")
        };
        Self {
            tx,
            rx,
            tx_direction_tag,
            rx_direction_tag,
            replay_window: ReplayWindow::new(),
            sas_code: keys.sas_code.clone(),
        }
    }

    fn make_nonce(dir: [u8; 4], sequence: u64) -> [u8; 12] {
        let mut nonce = [0u8; 12];
        nonce[0..4].copy_from_slice(&dir);
        nonce[4..12].copy_from_slice(&sequence.to_be_bytes());
        nonce
    }

    pub fn encrypt(
        &self,
        sequence: u64,
        aad: &[u8],
        plaintext: &[u8],
    ) -> Result<Vec<u8>, SecurityError> {
        let nonce_bytes = Self::make_nonce(self.tx_direction_tag, sequence);
        let nonce = Nonce::from_slice(&nonce_bytes);
        self.tx
            .encrypt(
                nonce,
                Payload {
                    msg: plaintext,
                    aad,
                },
            )
            .map_err(|_| SecurityError::AeadFailed)
    }

    pub fn decrypt(
        &mut self,
        sequence: u64,
        aad: &[u8],
        ciphertext: &[u8],
    ) -> Result<Vec<u8>, SecurityError> {
        self.replay_window.check(sequence)?;
        let nonce_bytes = Self::make_nonce(self.rx_direction_tag, sequence);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let plaintext = self
            .rx
            .decrypt(
                nonce,
                Payload {
                    msg: ciphertext,
                    aad,
                },
            )
            .map_err(|_| SecurityError::AeadFailed)?;
        self.replay_window.accept(sequence);
        Ok(plaintext)
    }
}

/// Compute human-readable fingerprint from an Ed25519 public key.
pub fn key_fingerprint(pubkey_hex: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(pubkey_hex.as_bytes());
    let digest = hasher.finalize();
    let hex_digest = hex::encode(&digest[..8]);
    hex_digest
        .as_bytes()
        .chunks(4)
        .map(|c| std::str::from_utf8(c).unwrap_or(""))
        .collect::<Vec<_>>()
        .join("-")
        .to_uppercase()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairedDevice {
    pub device_id: Uuid,
    pub device_name: String,
    pub identity_pubkey_hex: String,
    pub fingerprint: String,
    pub paired_at: DateTime<Utc>,
    pub last_seen_at: Option<DateTime<Utc>>,
    pub last_transport: Option<phonemic_protocol::TransportKind>,
    pub last_address: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct TrustStoreData {
    pub receiver_id: Option<Uuid>,
    pub receiver_secret_hex: Option<String>,
    pub paired_devices: HashMap<Uuid, PairedDevice>,
}

/// Persistent trust store with owner-only permissions on Unix.
pub struct TrustStore {
    path: std::path::PathBuf,
    data: TrustStoreData,
}

impl TrustStore {
    pub fn load_or_init(path: impl AsRef<Path>) -> Result<Self, SecurityError> {
        let path = path.as_ref().to_path_buf();
        if path.exists() {
            let raw = fs::read_to_string(&path)?;
            if !raw.trim().is_empty() {
                let data: TrustStoreData = serde_json::from_str(&raw)?;
                return Ok(Self { path, data });
            }
        }
        let id = IdentityKeyPair::generate();
        let data = TrustStoreData {
            receiver_id: Some(Uuid::new_v4()),
            receiver_secret_hex: Some(hex::encode(id.secret_bytes())),
            paired_devices: HashMap::new(),
        };
        let store = Self { path, data };
        store.save()?;
        Ok(store)
    }

    pub fn save(&self) -> Result<(), SecurityError> {
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(&self.data)?;
        #[cfg(unix)]
        {
            use std::io::Write;
            use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
            let tmp_path = self.path.with_extension("json.tmp");
            let mut file = fs::OpenOptions::new()
                .write(true)
                .create(true)
                .truncate(true)
                .mode(0o600)
                .open(&tmp_path)?;
            file.write_all(json.as_bytes())?;
            file.sync_all()?;
            fs::set_permissions(&tmp_path, fs::Permissions::from_mode(0o600))?;
            fs::rename(&tmp_path, &self.path)?;
        }
        #[cfg(not(unix))]
        {
            fs::write(&self.path, json)?;
        }
        Ok(())
    }

    pub fn receiver_id(&self) -> Uuid {
        self.data.receiver_id.unwrap_or_else(Uuid::nil)
    }

    pub fn receiver_identity(&self) -> Result<IdentityKeyPair, SecurityError> {
        let hex_secret =
            self.data
                .receiver_secret_hex
                .as_deref()
                .ok_or(SecurityError::InvalidKeyLength {
                    expected: 32,
                    actual: 0,
                })?;
        let raw = hex::decode(hex_secret)?;
        let arr: [u8; 32] =
            raw.try_into()
                .map_err(|v: Vec<u8>| SecurityError::InvalidKeyLength {
                    expected: 32,
                    actual: v.len(),
                })?;
        Ok(IdentityKeyPair::from_secret_bytes(&arr))
    }

    pub fn is_trusted(&self, device_id: &Uuid) -> bool {
        self.data.paired_devices.contains_key(device_id)
    }

    pub fn get(&self, device_id: &Uuid) -> Option<&PairedDevice> {
        self.data.paired_devices.get(device_id)
    }

    pub fn list(&self) -> Vec<PairedDevice> {
        let mut out: Vec<_> = self.data.paired_devices.values().cloned().collect();
        out.sort_by(|a, b| a.device_name.cmp(&b.device_name));
        out
    }

    pub fn upsert_paired(&mut self, device: PairedDevice) -> Result<(), SecurityError> {
        self.data.paired_devices.insert(device.device_id, device);
        self.save()
    }

    pub fn forget(&mut self, device_id: &Uuid) -> Result<bool, SecurityError> {
        let removed = self.data.paired_devices.remove(device_id).is_some();
        if removed {
            self.save()?;
        }
        Ok(removed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_exchange_and_aead_roundtrip_with_replay_protection() {
        let client_eph = EphemeralExchange::new();
        let server_eph = EphemeralExchange::new();

        let client_pub = client_eph.public_hex();
        let server_pub = server_eph.public_hex();

        let c_nonce = random_bytes_32();
        let s_nonce = random_bytes_32();

        let c_keys = client_eph
            .complete(&server_pub, &c_nonce, &s_nonce, false)
            .unwrap();
        let s_keys = server_eph
            .complete(&client_pub, &c_nonce, &s_nonce, true)
            .unwrap();

        assert_eq!(c_keys.sas_code, s_keys.sas_code);

        let c_cipher = SessionCipher::new(&c_keys, false);
        let mut s_cipher = SessionCipher::new(&s_keys, true);

        let aad = b"PHM1-header-aad";
        let ct = c_cipher.encrypt(1, aad, b"opus-audio-frame").unwrap();
        let pt = s_cipher.decrypt(1, aad, &ct).unwrap();
        assert_eq!(pt, b"opus-audio-frame");

        // Replaying sequence 1 must fail.
        assert!(matches!(
            s_cipher.decrypt(1, aad, &ct),
            Err(SecurityError::ReplayDetected(1))
        ));

        // Out-of-order within window succeeds once, then fails on replay.
        let ct5 = c_cipher.encrypt(5, aad, b"frame5").unwrap();
        let ct3 = c_cipher.encrypt(3, aad, b"frame3").unwrap();
        assert_eq!(s_cipher.decrypt(5, aad, &ct5).unwrap(), b"frame5");
        assert_eq!(s_cipher.decrypt(3, aad, &ct3).unwrap(), b"frame3");
        assert!(matches!(
            s_cipher.decrypt(3, aad, &ct3),
            Err(SecurityError::ReplayDetected(3))
        ));
    }

    #[test]
    fn ed25519_pairing_signature_verification() {
        let kp = IdentityKeyPair::generate();
        let msg = b"pair-challenge-nonce";
        let sig = kp.sign_hex(msg);
        verify_signature_hex(&kp.public_key_hex(), msg, &sig).unwrap();
        assert!(matches!(
            verify_signature_hex(&kp.public_key_hex(), b"tampered", &sig),
            Err(SecurityError::InvalidSignature)
        ));
    }

    #[test]
    fn forged_packet_does_not_mutate_replay_window() {
        let client_eph = EphemeralExchange::new();
        let server_eph = EphemeralExchange::new();
        let c_pub = client_eph.public_hex();
        let s_pub = server_eph.public_hex();
        let c_nonce = random_bytes_32();
        let s_nonce = random_bytes_32();

        let c_keys = client_eph
            .complete(&s_pub, &c_nonce, &s_nonce, false)
            .unwrap();
        let s_keys = server_eph
            .complete(&c_pub, &c_nonce, &s_nonce, true)
            .unwrap();
        let c_cipher = SessionCipher::new(&c_keys, false);
        let mut s_cipher = SessionCipher::new(&s_keys, true);

        let aad = b"PHM1-header-aad";
        let ct1 = c_cipher.encrypt(1, aad, b"legit-1").unwrap();
        assert_eq!(s_cipher.decrypt(1, aad, &ct1).unwrap(), b"legit-1");

        // Attacker injects forged packet with huge sequence number and invalid ciphertext.
        let forged_ct = vec![0xAA; 32];
        assert!(matches!(
            s_cipher.decrypt(1_000_000, aad, &forged_ct),
            Err(SecurityError::AeadFailed)
        ));

        // Legitimate packet with sequence 2 must still be accepted (window not shifted!).
        let ct2 = c_cipher.encrypt(2, aad, b"legit-2").unwrap();
        assert_eq!(s_cipher.decrypt(2, aad, &ct2).unwrap(), b"legit-2");
    }

    #[cfg(unix)]
    #[test]
    fn trust_store_created_with_owner_only_permissions() {
        use std::os::unix::fs::PermissionsExt;
        let tmp = std::env::temp_dir().join(format!("phonemic_sec05_{}", Uuid::new_v4()));
        let path = tmp.join("trust_store.json");
        let store = TrustStore::load_or_init(&path).unwrap();
        store.save().unwrap();
        let mode = fs::metadata(&path).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o600);
        let _ = fs::remove_dir_all(&tmp);
    }
}
