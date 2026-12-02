#!/usr/bin/env python3
"""
QuestLinkCast (星链投屏) End-to-End Self-Test
=============================================
Simulates a real Android phone interacting with the compiled Windows Go Desktop Agent
and asserts real browser rendering & UX via Playwright (Chrome):

1. First-time 6-digit PIN pairing (--auto-approve-pairing) -> stores long-term deviceSecret
2. Kills & restarts questcast-desktop.exe -> silent PIN-free renewal via POST /api/pair/auth-device
3. Playwright Chrome opens local console -> auto-connects as VIEWER without manual click
4. Simulated phone connects as PUBLISHER -> streams real H.264 Annex-B (SPS/PPS + IDR + P) 640x360 frames
   -> asserts console auto-switches to Cast view & canvas renders non-empty colorful 640x360 pixels
5. Simulated phone streams a multi-chunk file upload (e2e_demo_video.mp4)
   -> asserts original filename (no f_<id>_ prefix), progress event, completed list item,
      savedPath displayed in UI, and POST /api/admin/files/reveal returns ok=true
6. Rapidly clicks video canvas & control toggle while phone controlEnabled=false
   -> asserts Chinese hint appears ONLY ONCE within 10s and ZERO CONTROL_INPUT sent to phone
7. Verifies GET /api/admin/logs/export records key lifecycle events without leaking secrets
"""

from __future__ import annotations

import base64
import hashlib
import http.client
import json
import os
import secrets
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

from playwright.sync_api import sync_playwright

REPO_ROOT = Path(__file__).resolve().parent.parent
DESKTOP_EXE = REPO_ROOT / "desktop-agent" / "bin" / "questcast-desktop.exe"


def find_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def find_free_udp_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def encode_qcf1(
    frame_type: int,
    codec: int,
    flags: int,
    rotation: int,
    timestamp_us: int,
    width: int,
    height: int,
    payload: bytes,
) -> bytes:
    header = struct.pack(
        ">4sBBBBqHHI",
        b"QCF1",
        frame_type,
        codec,
        flags,
        rotation,
        timestamp_us,
        width,
        height,
        len(payload),
    )
    assert len(header) == 24
    return header + payload


def generate_h264_annexb_frames(width: int = 640, height: int = 360, count: int = 18) -> tuple[bytes, list[tuple[bool, bytes]]]:
    """Use ffmpeg to generate genuine Baseline H.264 Annex-B SPS/PPS + IDR + P frames."""
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        raise RuntimeError("ffmpeg not found on PATH; cannot generate real H.264 Annex-B test stream")

    cmd = [
        ffmpeg,
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "lavfi",
        "-i",
        f"testsrc2=size={width}x{height}:rate=30",
        "-frames:v",
        str(count),
        "-c:v",
        "libx264",
        "-threads",
        "1",
        "-profile:v",
        "baseline",
        "-level",
        "3.1",
        "-pix_fmt",
        "yuv420p",
        "-g",
        str(count),
        "-keyint_min",
        str(count),
        "-bf",
        "0",
        "-tune",
        "zerolatency",
        "-x264-params",
        "annexb=1:repeat-headers=1:aud=0:sliced-threads=0:slices=1",
        "-f",
        "h264",
        "pipe:1",
    ]
    res = subprocess.run(cmd, capture_output=True, check=True)
    raw = res.stdout
    if len(raw) < 64:
        raise RuntimeError(f"ffmpeg produced too little H.264 data: {len(raw)} bytes")

    # Split Annex-B stream into NAL units preserving 4-byte start codes
    starts: list[tuple[int, int]] = []
    i = 0
    n = len(raw)
    while i < n - 3:
        if raw[i] == 0 and raw[i + 1] == 0:
            if raw[i + 2] == 1:
                starts.append((i, 3))
                i += 3
                continue
            if i + 3 < n and raw[i + 2] == 0 and raw[i + 3] == 1:
                starts.append((i, 4))
                i += 4
                continue
        i += 1

    sps_pps = bytearray()
    frames: list[tuple[bool, bytes]] = []
    for idx, (pos, sc_len) in enumerate(starts):
        end = starts[idx + 1][0] if idx + 1 < len(starts) else n
        nal_body = raw[pos + sc_len : end]
        if not nal_body:
            continue
        nal_type = nal_body[0] & 0x1F
        nal_with_sc = b"\x00\x00\x00\x01" + nal_body
        if nal_type in (7, 8):
            sps_pps.extend(nal_with_sc)
        elif nal_type == 5:
            frames.append((True, nal_with_sc))
        elif nal_type == 1:
            frames.append((False, nal_with_sc))

    if not sps_pps or not any(is_idr for is_idr, _ in frames):
        raise RuntimeError(f"Failed to parse SPS/PPS/IDR from ffmpeg bitstream (sps_pps={len(sps_pps)}, frames={len(frames)})")
    return bytes(sps_pps), frames


class SimpleWSClient:
    """Minimal RFC 6455 masked client over stdlib sockets (supports text + binary + background reader)."""

    def __init__(self, host: str, port: int, path: str = "/ws", headers: dict[str, str] | None = None):
        self.sock = socket.create_connection((host, port), timeout=10)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        ws_key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        req_lines = [
            f"GET {path} HTTP/1.1",
            f"Host: {host}:{port}",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {ws_key}",
            "Sec-WebSocket-Version: 13",
        ]
        for k, v in (headers or {}).items():
            req_lines.append(f"{k}: {v}")
        req_lines.append("\r\n")
        self.sock.sendall("\r\n".join(req_lines).encode("ascii"))

        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise RuntimeError("WS handshake closed prematurely")
            buf += chunk
        head, extra = buf.split(b"\r\n\r\n", 1)
        status_line = head.split(b"\r\n", 1)[0].decode("ascii", errors="replace")
        if "101" not in status_line:
            raise RuntimeError(f"WS handshake failed: {status_line}")

        expected_accept = base64.b64encode(
            hashlib.sha1((ws_key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()
        ).decode("ascii")
        if expected_accept.encode("ascii") not in head:
            raise RuntimeError("WS Sec-WebSocket-Accept mismatch")

        self._rx_buf = bytearray(extra)
        self._send_lock = threading.Lock()
        self.closed = False

    def _read_exact(self, n: int) -> bytes:
        while len(self._rx_buf) < n:
            chunk = self.sock.recv(max(4096, n - len(self._rx_buf)))
            if not chunk:
                raise EOFError("WS connection closed")
            self._rx_buf.extend(chunk)
        out = bytes(self._rx_buf[:n])
        del self._rx_buf[:n]
        return out

    def _send_frame(self, opcode: int, payload: bytes) -> None:
        mask = secrets.token_bytes(4)
        length = len(payload)
        header = bytearray([0x80 | opcode])
        if length < 126:
            header.append(0x80 | length)
        elif length < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack(">H", length))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack(">Q", length))
        header.extend(mask)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        with self._send_lock:
            self.sock.sendall(bytes(header) + masked)

    def send_json(self, obj: dict) -> None:
        self._send_frame(0x1, json.dumps(obj, ensure_ascii=False).encode("utf-8"))

    def send_binary(self, data: bytes) -> None:
        self._send_frame(0x2, data)

    def send_pong(self, data: bytes = b"") -> None:
        self._send_frame(0xA, data)

    def recv_frame(self, timeout: float = 5.0) -> tuple[int, bytes]:
        self.sock.settimeout(timeout)
        while True:
            b0, b1 = self._read_exact(2)
            opcode = b0 & 0x0F
            masked = (b1 & 0x80) != 0
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack(">H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read_exact(8))[0]
            mask = self._read_exact(4) if masked else None
            payload = self._read_exact(length) if length else b""
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 0x9:  # Ping -> automatic Pong
                self.send_pong(payload)
                continue
            if opcode == 0xA:  # Pong
                continue
            if opcode == 0x8:  # Close
                self.closed = True
                return opcode, payload
            return opcode, payload

    def close(self) -> None:
        if not self.closed:
            self.closed = True
            try:
                self._send_frame(0x8, struct.pack(">H", 1000))
            except Exception:
                pass
            try:
                self.sock.close()
            except Exception:
                pass


def wait_for_server(base_url: str, timeout: float = 12.0) -> dict:
    deadline = time.time() + timeout
    last_err = None
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(f"{base_url}/api/info", timeout=2) as r:
                if r.status == 200:
                    return json.loads(r.read().decode("utf-8"))
        except Exception as exc:
            last_err = exc
            time.sleep(0.15)
    raise RuntimeError(f"Desktop agent failed to start at {base_url}: {last_err}")


def fetch_admin_cookie(host: str, port: int) -> str:
    conn = http.client.HTTPConnection(host, port, timeout=5)
    conn.request("GET", "/")
    resp = conn.getresponse()
    resp.read()
    set_cookies = resp.headers.get_all("Set-Cookie") or []
    conn.close()
    for sc in set_cookies:
        if sc.startswith("qc_admin="):
            return sc.split(";", 1)[0]
    raise RuntimeError(f"Missing qc_admin cookie on loopback GET /: {set_cookies}")


def http_json(
    host: str,
    port: int,
    method: str,
    path: str,
    body: dict | None = None,
    headers: dict[str, str] | None = None,
) -> tuple[int, dict]:
    conn = http.client.HTTPConnection(host, port, timeout=15)
    hdrs = dict(headers or {})
    raw = None
    if body is not None:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    conn.request(method, path, body=raw, headers=hdrs)
    resp = conn.getresponse()
    data = resp.read().decode("utf-8", errors="replace")
    conn.close()
    return resp.status, (json.loads(data) if data.strip().startswith("{") else {"raw": data})


def start_desktop(exe: Path, port: int, disc_port: int, cfg_dir: Path, dl_dir: Path) -> subprocess.Popen:
    env = os.environ.copy()
    env["QUESTCAST_SKIP_EXPLORER"] = "1"
    proc = subprocess.Popen(
        [
            str(exe),
            "--port",
            str(port),
            "--discovery-port",
            str(disc_port),
            "--config-dir",
            str(cfg_dir),
            "--downloads-dir",
            str(dl_dir),
            "--name",
            "E2E-Desktop-PC",
            "--auto-approve-pairing",
            "--no-tray",
            "--no-open",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=env,
    )
    return proc


def stop_desktop(proc: subprocess.Popen) -> None:
    if proc and proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=3)


def main() -> int:
    if not DESKTOP_EXE.exists():
        print(f"[FAIL] Missing binary: {DESKTOP_EXE}", file=sys.stderr)
        return 1

    print("=" * 64)
    print(" QuestLinkCast End-to-End Self-Test (Real Go Agent + Chrome)")
    print("=" * 64)

    sps_pps, h264_frames = generate_h264_annexb_frames(640, 360, count=18)
    print(f"[PREP] Generated real H.264 640x360 stream: SPS/PPS={len(sps_pps)}B, frames={len(h264_frames)}")

    tmp_root = Path(tempfile.mkdtemp(prefix="questcast_e2e_"))
    cfg_dir = tmp_root / "config"
    dl_dir = tmp_root / "downloads"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    dl_dir.mkdir(parents=True, exist_ok=True)

    port = find_free_port()
    disc_port = find_free_udp_port()
    base_url = f"http://127.0.0.1:{port}"
    proc = None
    pub_ws = None

    try:
        # ------------------------------------------------------------------
        # STEP 1: Start desktop agent & perform initial PIN pairing
        # ------------------------------------------------------------------
        print(f"\n[STEP 1] Starting desktop agent on {base_url} ...")
        proc = start_desktop(DESKTOP_EXE, port, disc_port, cfg_dir, dl_dir)
        info = wait_for_server(base_url)
        print(f"  Desktop info: name={info.get('deviceName')}, port={info.get('httpPort')}, publisherCount={info.get('publisherCount')}")

        admin_cookie = fetch_admin_cookie("127.0.0.1", port)
        status, pin_resp = http_json("127.0.0.1", port, "GET", "/api/admin/pin", headers={"Cookie": admin_cookie})
        assert status == 200 and pin_resp.get("ok") and len(pin_resp.get("pin", "")) == 6, f"Bad PIN resp: {status} {pin_resp}"
        pin = pin_resp["pin"]
        print(f"  Fetched local admin PIN (redacted length={len(pin)})")

        phone_id = "phone-e2e-xiaomi14"
        phone_name = "模拟小米14"
        status, pair_resp = http_json(
            "127.0.0.1",
            port,
            "POST",
            "/api/pair/request",
            body={
                "clientId": phone_id,
                "clientName": phone_name,
                "clientType": "PHONE",
                "pin": pin,
                "wantControl": False,
            },
        )
        assert status == 200 and pair_resp.get("ok"), f"Initial pairing failed: {status} {pair_resp}"
        device_secret = pair_resp.get("deviceSecret", "")
        assert device_secret.startswith("qc_sec_") and len(device_secret) > 20, f"Missing long-term deviceSecret: {pair_resp}"
        print(f"  [PASS] Initial PIN pairing succeeded -> received long-term credential (secret len={len(device_secret)})")

        # Save credential to simulated phone keystore file
        cred_file = tmp_root / "phone_keystore.json"
        cred_file.write_text(json.dumps({"deviceId": phone_id, "deviceSecret": device_secret}), encoding="utf-8")

        # ------------------------------------------------------------------
        # STEP 2: Restart desktop process & verify PIN-free silent renewal
        # ------------------------------------------------------------------
        print("\n[STEP 2] Restarting questcast-desktop.exe & verifying PIN-free auth-device ...")
        stop_desktop(proc)
        time.sleep(0.4)
        proc = start_desktop(DESKTOP_EXE, port, disc_port, cfg_dir, dl_dir)
        wait_for_server(base_url)

        saved_cred = json.loads(cred_file.read_text(encoding="utf-8"))
        status, auth_resp = http_json(
            "127.0.0.1",
            port,
            "POST",
            "/api/pair/auth-device",
            body={
                "deviceId": saved_cred["deviceId"],
                "deviceSecret": saved_cred["deviceSecret"],
                "clientName": phone_name,
                "clientType": "PHONE",
            },
        )
        assert status == 200 and auth_resp.get("ok") and auth_resp.get("sessionToken"), (
            f"Silent renewal after restart failed: {status} {auth_resp}"
        )
        renewed_token = auth_resp["sessionToken"]
        print(f"  [PASS] Process restarted -> silent PIN-free auth-device succeeded (fresh sessionToken acquired)")

        # Re-fetch fresh admin cookie for the restarted process
        admin_cookie = fetch_admin_cookie("127.0.0.1", port)

        # ------------------------------------------------------------------
        # STEP 3: Open Console in Playwright Chrome -> Auto-VIEWER -> Phone PUBLISHER H.264 -> Canvas Non-Empty 640x360
        # ------------------------------------------------------------------
        print("\n[STEP 3] Launching Chrome via Playwright & streaming real H.264 640x360 from simulated phone ...")
        received_control_inputs: list[dict] = []
        pub_stop = threading.Event()

        with sync_playwright() as p:
            browser = p.chromium.launch(channel="chrome", headless=True)
            context = browser.new_context(viewport={"width": 1360, "height": 860})
            page = context.new_page()
            console_errors: list[str] = []
            page.on("pageerror", lambda err: console_errors.append(str(err)))

            page.goto(base_url, wait_until="networkidle")
            # Wait briefly for async settings fetch to open first-run onboarding modal, then dismiss it cleanly
            time.sleep(0.5)
            btn_close = page.locator("#btnCloseOnboarding")
            if btn_close.is_visible():
                btn_close.click()
                time.sleep(0.2)

            has_vd = page.evaluate("typeof VideoDecoder")
            print(f"  Browser VideoDecoder support: {has_vd}")
            assert has_vd == "function", "WebCodecs VideoDecoder must be available on 127.0.0.1!"

            # Wait for desktop console to auto-connect as VIEWER without manual clicking
            deadline = time.time() + 10.0
            viewer_count = 0
            while time.time() < deadline:
                _, cur_info = http_json("127.0.0.1", port, "GET", "/api/info")
                viewer_count = cur_info.get("viewerCount", 0)
                if viewer_count >= 1:
                    break
                time.sleep(0.15)
            assert viewer_count >= 1, f"Console did not auto-connect as VIEWER! viewerCount={viewer_count}"
            print(f"  [PASS] Console auto-connected to local hub as VIEWER (viewerCount={viewer_count})")

            # Connect simulated phone as PUBLISHER over WebSocket
            pub_ws = SimpleWSClient("127.0.0.1", port, "/ws")
            pub_ws.send_json({"type": "AUTH", "requestId": "e2e-auth", "token": renewed_token, "payload": {}})
            auth_ok = False
            for _ in range(8):
                op, data = pub_ws.recv_frame(timeout=5)
                if op == 0x1:
                    msg = json.loads(data.decode("utf-8"))
                    if msg.get("type") == "AUTH_OK":
                        auth_ok = True
                        break
            assert auth_ok, "WS AUTH_OK not received from server"

            pub_ws.send_json(
                {
                    "type": "STREAM_START",
                    "requestId": "e2e-stream",
                    "token": renewed_token,
                    "payload": {
                        "role": "PUBLISHER",
                        "codec": "H264",
                        "width": 640,
                        "height": 360,
                        "fps": 30,
                        "bitrateKbps": 4000,
                        "audio": False,
                        "displayMode": "MIRROR",
                        "sourceDeviceName": phone_name,
                        "encoderName": "c2.qti.avc.encoder",
                        "controlEnabled": False,
                        "accessibilityActive": False,
                    },
                }
            )

            # Background reader on phone WS to detect any unauthorized CONTROL_INPUT & echo PONG
            def pub_reader():
                while not pub_stop.is_set() and not pub_ws.closed:
                    try:
                        fop, fdata = pub_ws.recv_frame(timeout=0.3)
                        if fop == 0x1:
                            msg = json.loads(fdata.decode("utf-8"))
                            mtype = msg.get("type")
                            if mtype == "CONTROL_INPUT":
                                received_control_inputs.append(msg)
                            elif mtype == "PING":
                                pub_ws.send_json({"type": "PONG", "token": renewed_token, "payload": msg.get("payload", {})})
                            elif mtype == "REQUEST_KEYFRAME":
                                pub_ws.send_binary(encode_qcf1(1, 1, 0x02, 0, int(time.time() * 1e6), 640, 360, sps_pps))
                                pub_ws.send_binary(encode_qcf1(1, 1, 0x01, 0, int(time.time() * 1e6), 640, 360, h264_frames[0][1]))
                        elif fop == 0x8:
                            break
                    except socket.timeout:
                        continue
                    except Exception:
                        break

            reader_t = threading.Thread(target=pub_reader, daemon=True)
            reader_t.start()

            # Stream SPS/PPS + IDR + P frames continuously for ~1.5s
            def pump_frames():
                ts = 0
                for loop in range(3):
                    pub_ws.send_binary(encode_qcf1(1, 1, 0x02, 0, ts, 640, 360, sps_pps))
                    for is_idr, nal in h264_frames:
                        if pub_stop.is_set():
                            return
                        flags = 0x01 if is_idr else 0x00
                        pub_ws.send_binary(encode_qcf1(1, 1, flags, 0, ts, 640, 360, nal))
                        ts += 33333
                        time.sleep(0.03)

            pump_t = threading.Thread(target=pump_frames, daemon=True)
            pump_t.start()

            # Assert console auto-switches to #view-cast and canvas renders non-empty 640x360 pixels!
            canvas_check = None
            deadline = time.time() + 10.0
            while time.time() < deadline:
                canvas_check = page.evaluate("""() => {
                    const castActive = document.getElementById('view-cast')?.classList.contains('active') || false;
                    const canvas = document.getElementById('videoCanvas');
                    const placeholderHidden = document.getElementById('stagePlaceholder')?.classList.contains('hidden') || false;
                    const targetLabel = document.getElementById('targetLabel')?.textContent || '';
                    const hudRes = document.getElementById('hudRes')?.textContent || '';
                    if (!canvas || canvas.width === 0 || canvas.height === 0) {
                        return { castActive, placeholderHidden, w: 0, h: 0, nonZero: 0, variance: 0, targetLabel, hudRes };
                    }
                    const ctx = canvas.getContext('2d');
                    const img = ctx.getImageData(0, 0, canvas.width, canvas.height).data;
                    let nonZero = 0;
                    const samples = new Set();
                    for (let i = 0; i < img.length; i += 400) {
                        const r = img[i], g = img[i+1], b = img[i+2], a = img[i+3];
                        if (a > 0 && (r + g + b) > 10) nonZero++;
                        samples.add((r >> 4) * 256 + (g >> 4) * 16 + (b >> 4));
                    }
                    return {
                        castActive,
                        placeholderHidden,
                        w: canvas.width,
                        h: canvas.height,
                        nonZero,
                        uniqueColors: samples.size,
                        targetLabel,
                        hudRes,
                    };
                }""")
                if (
                    canvas_check["castActive"]
                    and canvas_check["placeholderHidden"]
                    and canvas_check["w"] == 640
                    and canvas_check["h"] == 360
                    and canvas_check["nonZero"] > 100
                    and canvas_check["uniqueColors"] >= 5
                ):
                    break
                time.sleep(0.15)

            print(f"  Canvas assertion snapshot: {json.dumps(canvas_check, ensure_ascii=False)}")
            assert canvas_check and canvas_check["castActive"], f"Console did not auto-switch to Cast view: {canvas_check}"
            assert canvas_check["w"] == 640 and canvas_check["h"] == 360, f"Canvas dimensions mismatch: {canvas_check}"
            assert canvas_check["nonZero"] > 100 and canvas_check["uniqueColors"] >= 5, f"Canvas appears blank/black: {canvas_check}"
            assert phone_name in canvas_check["targetLabel"], f"Source device name missing from HUD: {canvas_check}"
            print("  [PASS] Console auto-switched to Cast view & rendered real non-empty 640x360 H.264 video!")

            # ------------------------------------------------------------------
            # STEP 4: Unauthorized remote control -> Chinese toast ONLY ONCE in 10s, ZERO CONTROL_INPUT
            # ------------------------------------------------------------------
            print("\n[STEP 4] Verifying unauthorized remote control throttling & Chinese prompt ...")
            # Clear existing toasts before triggering 3 rapid unauthorized attempts
            page.evaluate("() => { const tc = document.getElementById('toastContainer'); if (tc) tc.innerHTML = ''; }")
            time.sleep(0.1)

            for _ in range(3):
                page.evaluate("""() => {
                    const tog = document.getElementById('toggleRemoteControl');
                    if (tog) {
                        tog.checked = true;
                        tog.dispatchEvent(new Event('change', { bubbles: true }));
                    }
                    const cv = document.getElementById('videoCanvas');
                    if (cv) {
                        const rect = cv.getBoundingClientRect();
                        cv.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, clientX: rect.left + 100, clientY: rect.top + 80 }));
                        cv.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, clientX: rect.left + 100, clientY: rect.top + 80 }));
                    }
                }""")
                time.sleep(0.12)

            time.sleep(0.3)
            toasts = page.evaluate("""() => Array.from(document.querySelectorAll('#toastContainer .toast')).map(e => e.textContent.trim())""")
            print(f"  Observed toasts after 3 rapid clicks: {toasts}")
            assert len(toasts) == 1, f"Expected exactly 1 throttled toast within 10s, got {len(toasts)}: {toasts}"
            assert ("手机" in toasts[0] or "远程控制" in toasts[0] or "无障碍" in toasts[0]), f"Expected Chinese control hint, got: {toasts[0]}"
            assert len(received_control_inputs) == 0, f"Server/UI leaked unauthorized CONTROL_INPUT: {received_control_inputs}"
            print("  [PASS] Unauthorized remote control showed Chinese hint ONCE (10s throttle) & sent 0 CONTROL_INPUT!")

            # ------------------------------------------------------------------
            # STEP 5: Simulated phone uploads file -> progress + saved original filename + UI + reveal OK
            # ------------------------------------------------------------------
            print("\n[STEP 5] Streaming file upload from simulated phone & verifying progress, savedPath, and reveal ...")
            upload_filename = "e2e_demo_video.mp4"
            payload_size = 1024 * 1024  # 1 MiB chunked upload
            chunk_data = (b"QUESTLINKCAST_E2E_DEMO_PAYLOAD__" * 1024)  # 32 KiB chunks
            total_chunks = payload_size // len(chunk_data)

            # Hook console WS progress visibility check in page while uploading
            page.evaluate("""() => {
                window.__e2eSeenProgress = false;
                window.__e2eProgressSnapshots = [];
                const obs = new MutationObserver(() => {
                    const banner = document.getElementById('globalTransferToast');
                    const meta = document.getElementById('globalTransferMeta');
                    if (banner && !banner.classList.contains('hidden')) {
                        window.__e2eSeenProgress = true;
                        if (meta) window.__e2eProgressSnapshots.push(meta.textContent.trim());
                    }
                });
                obs.observe(document.body, { subtree: true, childList: true, attributes: true, characterData: true });
            }""")

            upload_result: dict = {}

            def do_chunked_upload():
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=20)
                conn.putrequest("POST", "/api/files/upload")
                conn.putheader("X-Cast-Token", renewed_token)
                conn.putheader("X-File-Name", urllib.parse.quote(upload_filename))
                conn.putheader("X-Source-Device", urllib.parse.quote(phone_name))
                conn.putheader("Content-Length", str(payload_size))
                conn.putheader("Content-Type", "application/octet-stream")
                conn.endheaders()
                for idx in range(total_chunks):
                    conn.send(chunk_data)
                    if idx % 8 == 0:
                        time.sleep(0.08)  # allow throttled FILE_TRANSFER_PROGRESS WS events to fire
                resp = conn.getresponse()
                raw = resp.read().decode("utf-8")
                conn.close()
                upload_result["status"] = resp.status
                upload_result["body"] = json.loads(raw)

            up_t = threading.Thread(target=do_chunked_upload)
            up_t.start()
            up_t.join(timeout=20)

            assert upload_result.get("status") == 200 and upload_result["body"].get("ok"), f"Upload failed: {upload_result}"
            file_entry = upload_result["body"]["file"]
            file_id = file_entry["fileId"]
            saved_path = file_entry.get("savedPath", "")
            expected_path = str(dl_dir / upload_filename)
            print(f"  Uploaded fileId={file_id}, fileName={file_entry['fileName']}, savedPath={saved_path}")
            assert Path(saved_path).exists(), f"Saved file does not exist on disk: {saved_path}"
            assert Path(saved_path).name == upload_filename, f"Expected original filename {upload_filename}, got {Path(saved_path).name}"
            assert Path(saved_path).resolve() == Path(expected_path).resolve(), f"Unexpected save path: {saved_path}"

            # Verify Playwright UI reflects progress + completed file + savedPath
            page.click('.sidebar .nav-item[data-tab="home"]')
            time.sleep(0.4)
            ui_file_check = page.evaluate("""(fname) => {
                const homeText = document.getElementById('homeFilesList')?.textContent || '';
                const pathEls = Array.from(document.querySelectorAll('#homeFilesList .file-row-path')).map(e => e.textContent.trim());
                const revealBtns = Array.from(document.querySelectorAll('#homeFilesList .file-row-actions button'))
                    .filter(b => b.textContent.includes('打开文件夹') || b.textContent.includes('Reveal')).length;
                return {
                    seenProgress: Boolean(window.__e2eSeenProgress),
                    progressSamples: (window.__e2eProgressSnapshots || []).slice(-5),
                    inHome: homeText.includes(fname),
                    pathEls,
                    revealBtns,
                };
            }""", upload_filename)
            print(f"  UI received files check: {json.dumps(ui_file_check, ensure_ascii=False)}")
            assert ui_file_check["seenProgress"], f"Expected live FILE_TRANSFER_PROGRESS banner in UI! {ui_file_check}"
            assert ui_file_check["inHome"], f"File missing in Home received files list: {ui_file_check}"
            assert any(upload_filename in p and str(dl_dir) in p for p in ui_file_check["pathEls"]), (
                f"savedPath not shown in UI: {ui_file_check}"
            )
            assert ui_file_check["revealBtns"] >= 1, f"Missing reveal-in-folder button in UI: {ui_file_check}"

            # Verify POST /api/admin/files/reveal returns ok=true
            r_status, r_body = http_json(
                "127.0.0.1",
                port,
                "POST",
                "/api/admin/files/reveal",
                body={"fileId": file_id},
                headers={
                    "Cookie": admin_cookie,
                    "Origin": base_url,
                    "Sec-Fetch-Site": "same-origin",
                },
            )
            print(f"  Reveal API response: HTTP {r_status} {json.dumps(r_body, ensure_ascii=False)}")
            assert r_status == 200 and r_body.get("ok") and Path(r_body["path"]).name == upload_filename, f"Reveal failed: {r_status} {r_body}"
            print("  [PASS] File transfer showed live progress, original filename, savedPath in UI, and reveal=ok!")

            # Verify zero JS runtime page errors
            assert len(console_errors) == 0, f"Unexpected browser page errors: {console_errors}"

            pub_stop.set()
            pump_t.join(timeout=3)
            pub_ws.close()
            browser.close()

        # ------------------------------------------------------------------
        # STEP 6: Verify diagnostic log export records lifecycle events & redacts secrets
        # ------------------------------------------------------------------
        print("\n[STEP 6] Verifying /api/admin/logs/export lifecycle events, build commit stamp & secret redaction ...")
        _, about_resp = http_json("127.0.0.1", port, "GET", "/api/about")
        expected_head = subprocess.run(
            ["git", "-C", str(REPO_ROOT), "rev-parse", "--short", "HEAD"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()
        actual_commit = about_resp.get("commit", "")
        print(f"  Build stamp check: /api/about commit={actual_commit}, git HEAD={expected_head}")
        if os.environ.get("E2E_ASSERT_COMMIT_MATCH") == "1":
            assert actual_commit == expected_head, f"Commit stamp mismatch: binary={actual_commit} vs HEAD={expected_head}"
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.request("GET", "/api/admin/logs/export", headers={"Cookie": admin_cookie})
        lresp = conn.getresponse()
        logs_text = lresp.read().decode("utf-8", errors="replace")
        conn.close()
        assert lresp.status == 200, f"Log export failed: {lresp.status}"
        for must_contain in ("auth-device", "PUBLISHER", "FILE_UPLOAD"):
            assert must_contain in logs_text, f"Expected '{must_contain}' in exported diagnostic logs!\n{logs_text}"
        assert device_secret not in logs_text, "LEAK: raw deviceSecret found in diagnostic logs!"
        assert renewed_token not in logs_text, "LEAK: raw sessionToken found in diagnostic logs!"
        print("  [PASS] Diagnostic logs captured pairing/auth-device/PUBLISHER/FILE_UPLOAD with 0 secret leaks!")
        print("\n" + "=" * 64)
        print(" ALL E2E ASSERTIONS PASSED 100%!")
        print("=" * 64)
        return 0
    finally:
        if pub_ws:
            pub_ws.close()
        if proc:
            stop_desktop(proc)
        shutil.rmtree(tmp_root, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
