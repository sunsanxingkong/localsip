#!/usr/bin/env python3
"""LocalSIP server: a small self-hosted SIP registrar + proxy for a LAN.

Pure Python 3 standard library, no dependencies.

Features
  - Digest-auth REGISTER (extensions defined in accounts.json, or --open)
  - Stateful proxying of INVITE / ACK / BYE / CANCEL / INFO / REFER / MESSAGE
    between registered extensions (works with the bundled Android app and
    with standard clients such as Linphone, using PCMU/G.711 audio)
  - Echo test extension (default 9999): answers and reflects your RTP audio
    back so a single phone can verify signalling + media end to end
  - Tiny HTTP status page (default port 8080, /status returns JSON)

Media (RTP) flows directly between the two phones; this server only handles
signalling, so both phones should be on the same LAN (or otherwise able to
reach each other's UDP ports).

Usage
  python3 sip_server.py                 # UDP 5060, HTTP 8080
  python3 sip_server.py --port 5060 --http-port 8080
  python3 sip_server.py --open          # allow any extension/password
"""
import argparse
import hashlib
import json
import os
import random
import re
import socket
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REALM = "localsip"
COMPACT = {
    "v": "via", "f": "from", "t": "to", "i": "call-id", "m": "contact",
    "l": "content-length", "c": "content-type", "s": "subject",
    "k": "supported", "e": "content-encoding", "o": "event",
    "u": "allow-events", "r": "refer-to", "b": "referred-by",
    "a": "accept-contact", "j": "reject-contact", "d": "request-disposition",
    "x": "session-expires",
}
REASONS = {
    100: "Trying", 180: "Ringing", 183: "Session Progress", 200: "OK",
    202: "Accepted", 400: "Bad Request", 401: "Unauthorized",
    403: "Forbidden", 404: "Not Found", 407: "Proxy Authentication Required",
    408: "Request Timeout", 480: "Temporarily Unavailable",
    481: "Call/Transaction Does Not Exist", 486: "Busy Here",
    487: "Request Terminated", 489: "Bad Event", 500: "Server Internal Error",
    603: "Decline",
}


def log(*args):
    print(time.strftime("%H:%M:%S"), *args, flush=True)


def md5hex(s):
    return hashlib.md5(s.encode()).hexdigest()


def parse_message(data):
    """Return dict with start line info, headers (name -> [values]), body."""
    text = data.decode("utf-8", "replace")
    head, _, body = text.partition("\r\n\r\n")
    if not _:
        head, _, body = text.partition("\n\n")
    lines = head.replace("\r\n", "\n").split("\n")
    if not lines or not lines[0].strip():
        return None
    msg = {"headers": {}, "raw_headers": [], "body": body}
    first = lines[0].strip()
    if first.startswith("SIP/2.0"):
        parts = first.split(" ", 2)
        msg["is_response"] = True
        msg["status"] = int(parts[1]) if len(parts) > 1 and parts[1].isdigit() else 0
        msg["reason"] = parts[2] if len(parts) > 2 else ""
    else:
        parts = first.split(" ")
        if len(parts) < 3:
            return None
        msg["is_response"] = False
        msg["method"] = parts[0].upper()
        msg["uri"] = parts[1]
    # unfold continuation lines
    unfolded = []
    for line in lines[1:]:
        if line[:1] in (" ", "\t") and unfolded:
            unfolded[-1] += " " + line.strip()
        elif ":" in line:
            unfolded.append(line)
    for line in unfolded:
        name, _, value = line.partition(":")
        name = name.strip().lower()
        name = COMPACT.get(name, name)
        value = value.strip()
        msg["headers"].setdefault(name, []).append(value)
        msg["raw_headers"].append((name, value))
    return msg


def hdr(msg, name, default=""):
    vals = msg["headers"].get(name)
    return vals[0] if vals else default


def uri_user(uri):
    m = re.search(r"sips?:([^@;>\s]+)@", uri or "")
    return m.group(1) if m else ""


def header_user(value):
    return uri_user(value)


def header_tag(value):
    m = re.search(r";tag=([^;\s>]+)", value or "")
    return m.group(1) if m else ""


def via_branch(via):
    m = re.search(r"branch=([^;\s]+)", via or "")
    return m.group(1) if m else ""


def parse_digest(value):
    out = {}
    for m in re.finditer(r'(\w+)=(?:"([^"]*)"|([^,\s]+))', value or ""):
        out[m.group(1).lower()] = m.group(2) if m.group(2) is not None else m.group(3)
    return out


class EchoSession:
    """Answers a call and reflects RTP packets back to the sender."""

    def __init__(self, server, call_id, client_addr):
        self.server = server
        self.call_id = call_id
        self.client_addr = client_addr
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("0.0.0.0", 0))
        self.sock.settimeout(1.0)
        self.port = self.sock.getsockname()[1]
        self.running = True
        self.seq = random.randint(0, 60000)
        self.ts = random.randint(0, 1_000_000)
        self.ssrc = random.randint(0, 0xFFFFFFFF)
        self.thread = threading.Thread(target=self._run, daemon=True)

    def start(self):
        self.thread.start()

    def stop(self):
        self.running = False
        try:
            self.sock.close()
        except OSError:
            pass

    def _run(self):
        peer = None
        idle_since = time.time()
        while self.running:
            try:
                data, addr = self.sock.recvfrom(2048)
            except socket.timeout:
                if time.time() - idle_since > 120:
                    break
                continue
            except OSError:
                break
            if len(data) < 12:
                continue
            peer = addr
            idle_since = time.time()
            payload = data[12:]
            self.seq = (self.seq + 1) & 0xFFFF
            self.ts = (self.ts + max(1, len(payload))) & 0xFFFFFFFF
            header = bytes([
                0x80, data[1] & 0x7F,
                (self.seq >> 8) & 0xFF, self.seq & 0xFF,
                (self.ts >> 24) & 0xFF, (self.ts >> 16) & 0xFF,
                (self.ts >> 8) & 0xFF, self.ts & 0xFF,
                (self.ssrc >> 24) & 0xFF, (self.ssrc >> 16) & 0xFF,
                (self.ssrc >> 8) & 0xFF, self.ssrc & 0xFF,
            ])
            try:
                self.sock.sendto(header + payload, peer)
            except OSError:
                break
        self.server.echo_sessions.pop(self.call_id, None)


DISCOVERY_PORT = 5062


def discovery_reply(data, sip_port, http_port):
    """Reply to a LAN discovery broadcast from the app, or None."""
    text = data.decode("utf-8", "replace").strip()
    if text.startswith("LOCALSIP_DISCOVER"):
        return f"LOCALSIP_SERVER 1 {sip_port} {http_port}".encode()
    return None


class SipServer:
    def __init__(self, host, port, accounts, open_register, echo_ext,
                 http_port=8080):
        self.host = host
        self.port = port
        self.http_port = http_port
        self.accounts = accounts
        self.open_register = open_register
        self.echo_ext = echo_ext
        self.secret = os.urandom(16).hex()
        self.registrations = {}   # ext -> {addr, contact, expires, display}
        self.dialogs = {}         # call-id -> {caller, callee, addrs...}
        self.branches = {}        # our via branch -> caller addr (for responses)
        self.seen = {}            # (branch, method) -> time, retransmission guard
        self.echo_sessions = {}   # call-id -> EchoSession
        self.lock = threading.Lock()
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((host, port))

    # ---------- helpers ----------
    def local_ip_for(self, addr):
        try:
            probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            probe.connect(addr)
            ip = probe.getsockname()[0]
            probe.close()
            return ip
        except OSError:
            return "127.0.0.1"

    def send(self, data, addr):
        if isinstance(data, str):
            data = data.encode()
        try:
            self.sock.sendto(data, addr)
        except OSError as e:
            log("send error", addr, e)

    def build_response(self, req, status, extra_headers=None, body="", to_tag=True):
        lines = [f"SIP/2.0 {status} {REASONS.get(status, '')}"]
        for via in req["headers"].get("via", []):
            lines.append(f"Via: {via}")
        lines.append(f"From: {hdr(req, 'from')}")
        to = hdr(req, "to")
        if to_tag and not header_tag(to):
            to = to + f";tag={random.randint(100000, 999999)}"
        lines.append(f"To: {to}")
        lines.append(f"Call-ID: {hdr(req, 'call-id')}")
        lines.append(f"CSeq: {hdr(req, 'cseq')}")
        if extra_headers:
            lines.extend(extra_headers)
        lines.append("Server: LocalSIP/1.0")
        if body:
            lines.append("Content-Type: application/sdp")
        lines.append(f"Content-Length: {len(body.encode())}")
        return "\r\n".join(lines) + "\r\n\r\n" + body

    def make_nonce(self):
        ts = str(int(time.time()))
        return ts + "." + md5hex(ts + self.secret)[:24]

    def nonce_ok(self, nonce):
        try:
            ts, sig = nonce.split(".", 1)
            if abs(time.time() - int(ts)) > 600:
                return False
            return sig == md5hex(ts + self.secret)[:24]
        except Exception:
            return False

    def check_auth(self, req, method):
        """Return (ok, username)."""
        auth = hdr(req, "authorization") or hdr(req, "proxy-authorization")
        if not auth:
            return False, ""
        d = parse_digest(auth)
        user = d.get("username", "")
        password = self.accounts.get(user)
        if password is None:
            if not self.open_register:
                return False, user
            password = ""  # open mode: any password accepted below via flag
        if not self.nonce_ok(d.get("nonce", "")):
            return False, user
        if self.open_register and user not in self.accounts:
            return True, user
        ha1 = md5hex(f"{user}:{REALM}:{password}")
        ha2 = md5hex(f"{method}:{d.get('uri', '')}")
        if d.get("qop"):
            expect = md5hex(
                f"{ha1}:{d['nonce']}:{d.get('nc', '')}:{d.get('cnonce', '')}"
                f":{d['qop']}:{ha2}")
        else:
            expect = md5hex(f"{ha1}:{d['nonce']}:{ha2}")
        return expect == d.get("response", ""), user

    def challenge(self, req, addr):
        nonce = self.make_nonce()
        extra = [
            f'WWW-Authenticate: Digest realm="{REALM}", nonce="{nonce}", '
            f'qop="auth", algorithm=MD5'
        ]
        self.send(self.build_response(req, 401, extra), addr)

    def live_registration(self, ext):
        reg = self.registrations.get(ext)
        if reg and reg["expires"] > time.time():
            return reg
        if reg:
            self.registrations.pop(ext, None)
        return None

    # ---------- request handlers ----------
    def handle_register(self, req, addr):
        ok, user = self.check_auth(req, "REGISTER")
        ext = header_user(hdr(req, "to")) or user
        if not ok:
            self.challenge(req, addr)
            return
        if user and ext and user != ext and not self.open_register:
            self.send(self.build_response(req, 403), addr)
            return
        contact = hdr(req, "contact")
        expires = None
        m = re.search(r"expires=(\d+)", contact)
        if m:
            expires = int(m.group(1))
        elif hdr(req, "expires"):
            try:
                expires = int(hdr(req, "expires"))
            except ValueError:
                expires = None
        if expires is None:
            expires = 3600
        expires = min(expires, 3600)
        with self.lock:
            if expires == 0 or contact.strip() == "*":
                self.registrations.pop(ext, None)
                log(f"unregistered {ext} from {addr[0]}:{addr[1]}")
            else:
                self.registrations[ext] = {
                    "addr": addr,
                    "contact": contact,
                    "expires": time.time() + expires,
                    "display": hdr(req, "from"),
                }
                log(f"registered {ext} at {addr[0]}:{addr[1]} for {expires}s")
        extra = []
        if contact and expires > 0:
            base = re.sub(r";expires=\d+", "", contact)
            extra.append(f"Contact: {base};expires={expires}")
        extra.append(f"Expires: {expires}")
        extra.append("Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, MESSAGE, INFO, REFER")
        self.send(self.build_response(req, 200, extra), addr)

    def forward_request(self, req, addr, target_addr, target_uri):
        """Proxy a request onward, remembering where responses go back."""
        branch = "z9hG4bK" + os.urandom(8).hex()
        server_ip = self.local_ip_for(addr)
        lines = [f"{req['method']} {target_uri} SIP/2.0"]
        lines.append(f"Via: SIP/2.0/UDP {server_ip}:{self.port};branch={branch};rport")
        try:
            max_fwd = int(hdr(req, "max-forwards", "70")) - 1
        except ValueError:
            max_fwd = 69
        lines.append(f"Max-Forwards: {max(0, max_fwd)}")
        lines.append(f"Record-Route: <sip:{server_ip}:{self.port};lr>")
        skip = {"via", "max-forwards", "content-length", "route",
                "record-route", "authorization", "proxy-authorization"}
        canonical = {
            "call-id": "Call-ID", "cseq": "CSeq", "content-type": "Content-Type",
            "www-authenticate": "WWW-Authenticate",
            "proxy-authenticate": "Proxy-Authenticate",
            "proxy-authorization": "Proxy-Authorization",
        }
        for name, value in req["raw_headers"]:
            if name in skip:
                continue
            lines.append(f"{canonical.get(name, name.title())}: {value}")
        for via in req["headers"].get("via", []):
            lines.append(f"Via: {via}")
        body = req["body"]
        lines.append(f"Content-Length: {len(body.encode())}")
        data = "\r\n".join(lines) + "\r\n\r\n" + body
        with self.lock:
            self.branches[branch] = {"addr": addr, "time": time.time()}
        self.send(data, target_addr)
        return branch

    def handle_invite(self, req, addr):
        caller = header_user(hdr(req, "from"))
        callee = uri_user(req["uri"]) or header_user(hdr(req, "to"))
        call_id = hdr(req, "call-id")
        log(f"INVITE {caller} -> {callee} ({call_id})")
        # provisional response stops retransmissions
        self.send(self.build_response(req, 100, to_tag=False), addr)

        if callee == self.echo_ext:
            self.answer_echo(req, addr, caller)
            return

        reg = self.live_registration(callee)
        if not reg:
            self.send(self.build_response(req, 480), addr)
            log(f"  callee {callee} not registered")
            return
        caller_reg = self.live_registration(caller)
        if not caller_reg and not self.open_register:
            self.send(self.build_response(req, 403), addr)
            log(f"  caller {caller} not registered")
            return
        target_uri = f"sip:{callee}@{reg['addr'][0]}:{reg['addr'][1]}"
        with self.lock:
            self.dialogs[call_id] = {
                "caller": caller, "callee": callee,
                "caller_addr": addr, "callee_addr": reg["addr"],
                "time": time.time(),
            }
        self.forward_request(req, addr, reg["addr"], target_uri)

    def answer_echo(self, req, addr, caller):
        call_id = hdr(req, "call-id")
        session = self.echo_sessions.get(call_id)
        if session is None:
            session = EchoSession(self, call_id, addr)
            self.echo_sessions[call_id] = session
            session.start()
        server_ip = self.local_ip_for(addr)
        sdp = (
            "v=0\r\n"
            f"o=localsip {int(time.time())} {int(time.time())} IN IP4 {server_ip}\r\n"
            "s=LocalSIP Echo\r\n"
            f"c=IN IP4 {server_ip}\r\n"
            "t=0 0\r\n"
            f"m=audio {session.port} RTP/AVP 0 8 101\r\n"
            "a=rtpmap:0 PCMU/8000\r\n"
            "a=rtpmap:8 PCMA/8000\r\n"
            "a=rtpmap:101 telephone-event/8000\r\n"
            "a=fmtp:101 0-16\r\n"
            "a=sendrecv\r\n"
        )
        extra = [f"Contact: <sip:{self.echo_ext}@{server_ip}:{self.port}>",
                 "Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, INFO"]
        self.send(self.build_response(req, 180), addr)
        self.send(self.build_response(req, 200, extra, body=sdp), addr)
        log(f"  echo test answered for {caller}, RTP port {session.port}")

    def handle_in_dialog(self, req, addr):
        """ACK / BYE / CANCEL / INFO / REFER / re-INVITE within a dialog."""
        method = req["method"]
        call_id = hdr(req, "call-id")
        if call_id in self.echo_sessions:
            if method == "BYE":
                self.echo_sessions[call_id].stop()
                self.echo_sessions.pop(call_id, None)
                self.send(self.build_response(req, 200), addr)
            elif method == "CANCEL":
                self.send(self.build_response(req, 200), addr)
            # ACK / INFO: nothing to do
            return
        dialog = self.dialogs.get(call_id)
        sender = header_user(hdr(req, "from"))
        if dialog:
            if sender == dialog["caller"]:
                target_addr, target_ext = dialog["callee_addr"], dialog["callee"]
            else:
                target_addr, target_ext = dialog["caller_addr"], dialog["caller"]
            # refresh target from live registration if it moved
            reg = self.live_registration(target_ext)
            if reg:
                target_addr = reg["addr"]
        else:
            target_ext = uri_user(req["uri"]) or header_user(hdr(req, "to"))
            reg = self.live_registration(target_ext)
            if not reg:
                if method != "ACK":
                    self.send(self.build_response(req, 481), addr)
                return
            target_addr = reg["addr"]
        if method == "CANCEL":
            # answer the CANCEL ourselves, forward it to the callee
            self.send(self.build_response(req, 200), addr)
        target_uri = f"sip:{target_ext}@{target_addr[0]}:{target_addr[1]}"
        self.forward_request(req, addr, target_addr, target_uri)
        if method == "BYE":
            with self.lock:
                self.dialogs.pop(call_id, None)

    def handle_message(self, req, addr):
        callee = uri_user(req["uri"]) or header_user(hdr(req, "to"))
        reg = self.live_registration(callee)
        if not reg:
            self.send(self.build_response(req, 480), addr)
            return
        target_uri = f"sip:{callee}@{reg['addr'][0]}:{reg['addr'][1]}"
        self.forward_request(req, addr, reg["addr"], target_uri)

    def handle_response(self, msg, data, addr):
        vias = msg["headers"].get("via", [])
        if not vias:
            return
        branch = via_branch(vias[0])
        with self.lock:
            route = self.branches.pop(branch, None) if msg["status"] >= 200 \
                else self.branches.get(branch)
        if not route:
            log(f"response {msg['status']} with unknown branch, dropped")
            return
        # strip our top Via, forward the rest verbatim
        text = data.decode("utf-8", "replace")
        head, sep, body = text.partition("\r\n\r\n")
        lines = head.split("\r\n")
        out = [lines[0]]
        stripped = False
        for line in lines[1:]:
            if not stripped and line.lower().startswith("via:"):
                # a single Via header may carry several comma-separated values
                value = line[4:].strip()
                if "," in value:
                    rest = value.split(",", 1)[1].strip()
                    out.append(f"Via: {rest}")
                stripped = True
                continue
            out.append(line)
        forwarded = "\r\n".join(out) + "\r\n\r\n" + body
        self.send(forwarded, route["addr"])

    def dispatch(self, data, addr):
        msg = parse_message(data)
        if not msg:
            return
        if msg["is_response"]:
            self.handle_response(msg, data, addr)
            return
        method = msg["method"]
        branch = via_branch(hdr(msg, "via"))
        key = (branch, method, hdr(msg, "call-id"))
        now = time.time()
        with self.lock:
            last = self.seen.get(key, 0)
            self.seen[key] = now
            # opportunistic cleanup
            if len(self.seen) > 2000:
                self.seen = {k: v for k, v in self.seen.items() if now - v < 60}
            if len(self.branches) > 2000:
                self.branches = {k: v for k, v in self.branches.items()
                                 if now - v["time"] < 120}
        if now - last < 0.4 and method in ("INVITE", "REGISTER", "MESSAGE"):
            # retransmission: for INVITE resend 100 Trying, else ignore
            if method == "INVITE":
                self.send(self.build_response(msg, 100, to_tag=False), addr)
            return
        try:
            if method == "REGISTER":
                self.handle_register(msg, addr)
            elif method == "INVITE":
                # re-INVITE inside an existing dialog goes the dialog route
                if hdr(msg, "call-id") in self.dialogs and header_tag(hdr(msg, "to")):
                    self.handle_in_dialog(msg, addr)
                else:
                    self.handle_invite(msg, addr)
            elif method in ("ACK", "BYE", "CANCEL", "INFO", "REFER", "UPDATE",
                            "PRACK", "NOTIFY"):
                self.handle_in_dialog(msg, addr)
            elif method == "MESSAGE":
                self.handle_message(msg, addr)
            elif method == "OPTIONS":
                extra = ["Allow: INVITE, ACK, BYE, CANCEL, OPTIONS, MESSAGE, INFO",
                         "Accept: application/sdp"]
                self.send(self.build_response(msg, 200, extra), addr)
            elif method == "SUBSCRIBE":
                extra = ["Expires: 0"]
                self.send(self.build_response(msg, 202, extra), addr)
            else:
                self.send(self.build_response(msg, 400), addr)
        except Exception as e:  # keep the server alive on bad input
            log("handler error", method, repr(e))

    def status(self):
        now = time.time()
        return {
            "server": "LocalSIP/1.0",
            "sip_port": self.port,
            "echo_extension": self.echo_ext,
            "registered": [
                {"extension": ext, "address": f"{r['addr'][0]}:{r['addr'][1]}",
                 "expires_in": int(r["expires"] - now)}
                for ext, r in sorted(self.registrations.items())
                if r["expires"] > now
            ],
            "active_dialogs": len(self.dialogs),
            "echo_sessions": len(self.echo_sessions),
        }

    def discovery_loop(self):
        """Answer app discovery broadcasts so phones find this server."""
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.bind(("0.0.0.0", DISCOVERY_PORT))
        except OSError as e:
            log(f"discovery responder disabled (port {DISCOVERY_PORT}: {e})")
            return
        log(f"discovery responder on udp://0.0.0.0:{DISCOVERY_PORT}")
        while True:
            try:
                data, addr = sock.recvfrom(1024)
            except OSError:
                continue
            reply = discovery_reply(data, self.port, self.http_port)
            if reply:
                try:
                    sock.sendto(reply, addr)
                except OSError:
                    pass

    def serve_forever(self):
        log(f"LocalSIP listening on udp://{self.host}:{self.port} "
            f"(echo ext {self.echo_ext}, "
            f"{'open registration' if self.open_register else str(len(self.accounts)) + ' accounts'})")
        while True:
            try:
                data, addr = self.sock.recvfrom(65535)
            except OSError as e:
                log("recv error", e)
                continue
            threading.Thread(target=self.dispatch, args=(data, addr),
                             daemon=True).start()


def start_http(server, http_port):
    if http_port <= 0:
        return

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path.startswith("/status"):
                body = json.dumps(server.status(), indent=2).encode()
                ctype = "application/json"
            else:
                st = server.status()
                rows = "".join(
                    f"<tr><td>{r['extension']}</td><td>{r['address']}</td>"
                    f"<td>{r['expires_in']}s</td></tr>"
                    for r in st["registered"]) or \
                    "<tr><td colspan=3>no extensions registered</td></tr>"
                body = (
                    "<!doctype html><meta charset=utf-8>"
                    "<title>LocalSIP</title>"
                    "<h1>LocalSIP server</h1>"
                    f"<p>SIP UDP port {st['sip_port']} &middot; "
                    f"echo test extension {st['echo_extension']} &middot; "
                    f"active dialogs {st['active_dialogs']}</p>"
                    "<table border=1 cellspacing=0 cellpadding=6>"
                    "<tr><th>Extension</th><th>Address</th><th>Expires</th></tr>"
                    f"{rows}</table>"
                ).encode()
                ctype = "text/html; charset=utf-8"
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    try:
        httpd = ThreadingHTTPServer(("0.0.0.0", http_port), Handler)
    except OSError as e:
        log(f"HTTP status page disabled (port {http_port}: {e})")
        return
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    log(f"status page on http://0.0.0.0:{http_port}/")


def load_accounts(path):
    if path and os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
        return {str(k): str(v) for k, v in data.items()}
    # default: 1001..1020, password 123456 -- change in accounts.json
    return {str(1000 + i): "123456" for i in range(1, 21)}


def main():
    ap = argparse.ArgumentParser(description="LocalSIP server")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=5060)
    ap.add_argument("--http-port", type=int, default=8080,
                    help="status page port, 0 disables")
    ap.add_argument("--accounts", default=os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "accounts.json"))
    ap.add_argument("--open", action="store_true",
                    help="allow any extension/password to register")
    ap.add_argument("--echo-ext", default="9999")
    args = ap.parse_args()

    accounts = load_accounts(args.accounts)
    server = SipServer(args.host, args.port, accounts, args.open, args.echo_ext,
                       http_port=args.http_port)
    start_http(server, args.http_port)
    threading.Thread(target=server.discovery_loop, daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        log("stopped")


if __name__ == "__main__":
    main()
