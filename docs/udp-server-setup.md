# Enabling UDP support (server setup)

The base app tunnels **TCP only**. SSH port forwarding carries TCP streams,
and SSH's built-in SOCKS proxy (the `-D` dynamic forward this app uses) does
not implement SOCKS5 `UDP ASSOCIATE`. To tunnel UDP you must run a small
helper on the server that relays **UDP encapsulated inside a TCP connection**,
which can then ride the SSH tunnel.

This guide uses [gost](https://github.com/go-gost/gost) as that helper. It runs
a **relay** listener bound to `localhost`, reachable only through your existing
SSH connection — so it opens **no new public ports**. The bundled tun2socks
library speaks the gost relay protocol directly (`relay://`), which carries UDP
over the TCP connection, so no extra client software is needed.

> **Heads up — trade-offs**
> - UDP-over-TCP suffers head-of-line blocking: a single lost packet stalls the
>   stream. This is fine for general browsing and QUIC/HTTP-3, but can make
>   real-time UDP (online games, VoIP) *worse* than not tunneling at all under
>   packet loss.
> - This requires installing software on the server, which the base app
>   deliberately avoids. Treat it as an opt-in advanced setup.

These instructions target **Ubuntu** (22.04 / 24.04) but apply to any
systemd-based Linux with minor changes.

---

## 1. Install gost

Download the latest release for your server's architecture from the
[gost releases page](https://github.com/go-gost/gost/releases). Pick the right
file: `linux_amd64` for most x86-64 VPS, `linux_arm64` for ARM servers.

```sh
# Example — check the releases page for the current version and exact filename.
GOST_VERSION=3.0.0
ARCH=amd64   # or arm64

cd /tmp
curl -fsSLO "https://github.com/go-gost/gost/releases/download/v${GOST_VERSION}/gost_${GOST_VERSION}_linux_${ARCH}.tar.gz"
tar -xzf "gost_${GOST_VERSION}_linux_${ARCH}.tar.gz"
sudo install -m 0755 gost /usr/local/bin/gost

gost -V   # verify it runs
```

## 2. Quick test (foreground)

Run gost as a relay listener bound to localhost only:

```sh
gost -L "relay://127.0.0.1:8000"
```

Binding to `127.0.0.1` is important: the relay must **not** be exposed to the
public internet. It is reached only through the SSH tunnel. No TLS is needed on
the relay because the SSH tunnel already encrypts everything.

Leave this running while you test from the app (see
[Client side](#4-client-side) below). Once it works, set it up as a service.

## 3. Run gost as a systemd service

Create a dedicated unprivileged user and a unit so gost starts on boot and
restarts on failure.

```sh
sudo useradd --system --no-create-home --shell /usr/sbin/nologin gost
```

Create `/etc/systemd/system/gost.service`:

```ini
[Unit]
Description=gost UDP-over-TCP relay (localhost only)
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=/usr/local/bin/gost -L "relay://127.0.0.1:8000"
User=gost
Restart=on-failure
RestartSec=2
# Hardening
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

Enable and start it:

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now gost.service
sudo systemctl status gost.service        # should be "active (running)"
ss -ltnp | grep 8000                       # should show 127.0.0.1:8000, not 0.0.0.0
```

Confirm it is **not** publicly reachable (run from another machine — should
fail / time out):

```sh
nc -vz YOUR_SERVER_PUBLIC_IP 8000   # expected: connection refused / timeout
```

## 4. Client side

In the app's **VPN preferences**:

1. Enable **UDP support (gost relay)**.
2. Set **gost relay port** to the port you chose (`8000` above).
3. Optionally enable **Route DNS through tunnel** to send DNS queries through
   the tunnel instead of bypassing it (only available with UDP support on).

The app forwards that port over the existing SSH connection and points its
bundled tun2socks engine at it using the gost relay protocol, so both TCP and
UDP traffic flow through the tunnel. No other client configuration is needed.

## 5. Updating / removing gost

```sh
# Update: replace the binary, then restart
sudo install -m 0755 /tmp/gost /usr/local/bin/gost
sudo systemctl restart gost.service

# Remove
sudo systemctl disable --now gost.service
sudo rm /etc/systemd/system/gost.service
sudo systemctl daemon-reload
sudo userdel gost
sudo rm /usr/local/bin/gost
```

## Troubleshooting

- **`ss` shows `0.0.0.0:8000`** — you bound to all interfaces. Use
  `127.0.0.1:8000` in the `-L` address so the proxy is only reachable through
  SSH.
- **TCP works but UDP doesn't** — confirm the listener uses the `relay://`
  scheme (not `socks5://`) and matches the port set in the app.
- **`journalctl -u gost.service`** shows gost's logs if the service fails to
  start.
- **Real-time UDP feels worse than without the tunnel** — expected; see the
  head-of-line blocking note above.
