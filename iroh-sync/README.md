# iroh-sync — Optional peer-to-peer transport for Desktop Sync

Optional [Iroh](https://www.iroh.computer/) (QUIC TLS 1.3 + NAT traversal) tunnel for Kotozute's Desktop Sync.

- **Phone (`android/`)**: builds `libkotozute_iroh.so` (`aarch64-linux-android`). When **Settings → Desktop Sync → Peer-to-peer (Iroh)** is switched on, it binds an Iroh endpoint with a persistent Ed25519 key in the app's private storage and forwards each incoming QUIC stream (`ALPN: kotozute-sync/1`) directly to `127.0.0.1:<PORT>`, where `DesktopSyncServer` enforces Kotozute's existing 6-digit pairing code and per-browser bearer token.
- **Computer (`proxy/`)**: builds `kotozute-iroh-proxy`, a small local proxy that forwards `http://127.0.0.1:8420` over Iroh to the phone's `EndpointId` shown in **Show link**.

## Building

### Android native library

```bash
rustup target add aarch64-linux-android
ANDROID_HOME=/path/to/android-sdk ./build-android.sh
```

Builds without `libkotozute_iroh.so` continue to compile and run normally; the Iroh switch is only shown when the native library is bundled.

### Desktop proxy

```bash
cargo build --release -p kotozute-iroh-proxy
./target/release/kotozute-iroh-proxy <ENDPOINT_ID>
# Then open http://127.0.0.1:8420 in your browser.
```

### Tests

```bash
cargo test
```
