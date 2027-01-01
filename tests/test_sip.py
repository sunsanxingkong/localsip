#!/usr/bin/env python3
"""End-to-end test: two fake phones register, call each other through the
proxy, hang up; then one calls the echo extension and checks RTP reflection.
Starts its own server instance on test ports."""
import hashlib
import os
import re
import socket
import subprocess
import sys
import time

SERVER = ("127.0.0.1", 15060)
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def md5(s):
    return hashlib.md5(s.encode()).hexdigest()


class Phone:
    def __init__(self, ext, password="123456"):
        self.ext = ext
        self.password = password
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.settimeout(3)
        self.port = self.sock.getsockname()[1]
        self.cseq = 0
        self.tag = f"tag{ext}"

    def send(self, text):
        self.sock.sendto(text.encode(), SERVER)

    def recv(self):
        data, _ = self.sock.recvfrom(65535)
        return data.decode()

    def request(self, method, uri, call_id, to, body="", extra=None, auth=None):
        self.cseq += 1
        lines = [
            f"{method} {uri} SIP/2.0",
            f"Via: SIP/2.0/UDP 127.0.0.1:{self.port};branch=z9hG4bK{os.urandom(4).hex()};rport",
            "Max-Forwards: 70",
            f"From: <sip:{self.ext}@127.0.0.1>;tag={self.tag}",
            f"To: {to}",
            f"Call-ID: {call_id}",
            f"CSeq: {self.cseq} {method}",
            f"Contact: <sip:{self.ext}@127.0.0.1:{self.port}>",
        ]
        if auth:
            lines.append(auth)
        if extra:
            lines.extend(extra)
        if body:
            lines.append("Content-Type: application/sdp")
        lines.append(f"Content-Length: {len(body.encode())}")
        text = "\r\n".join(lines) + "\r\n\r\n" + body
        self.send(text)
        return text

    def digest(self, method, uri, challenge):
        nonce = re.search(r'nonce="([^"]+)"', challenge).group(1)
        realm = re.search(r'realm="([^"]+)"', challenge).group(1)
        ha1 = md5(f"{self.ext}:{realm}:{self.password}")
        ha2 = md5(f"{method}:{uri}")
        nc, cnonce = "00000001", "abc123"
        resp = md5(f"{ha1}:{nonce}:{nc}:{cnonce}:auth:{ha2}")
        return (f'Authorization: Digest username="{self.ext}", realm="{realm}", '
                f'nonce="{nonce}", uri="{uri}", response="{resp}", '
                f'qop=auth, nc={nc}, cnonce="{cnonce}", algorithm=MD5')

    def register(self):
        uri = "sip:127.0.0.1"
        self.request("REGISTER", uri, f"reg-{self.ext}", f"<sip:{self.ext}@127.0.0.1>",
                     extra=["Expires: 300"])
        resp = self.recv()
        assert resp.startswith("SIP/2.0 401"), resp
        self.request("REGISTER", uri, f"reg-{self.ext}", f"<sip:{self.ext}@127.0.0.1>",
                     extra=["Expires: 300"], auth=self.digest("REGISTER", uri, resp))
        resp = self.recv()
        assert resp.startswith("SIP/2.0 200"), resp
        print(f"  {self.ext} registered")

    def sdp(self, rtp_port):
        return ("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\n"
                "c=IN IP4 127.0.0.1\r\nt=0 0\r\n"
                f"m=audio {rtp_port} RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\n")


def header(text, name):
    m = re.search(rf"^{name}: (.+)$", text, re.M | re.I)
    return m.group(1).strip() if m else ""


def respond(phone, req, status, body=""):
    lines = [f"SIP/2.0 {status} {'Ringing' if status == 180 else 'OK'}"]
    for via in re.findall(r"^Via: (.+)$", req, re.M):
        lines.append(f"Via: {via.strip()}")
    lines.append(f"From: {header(req, 'From')}")
    to = header(req, "To")
    if ";tag=" not in to:
        to += f";tag={phone.tag}"
    lines.append(f"To: {to}")
    lines.append(f"Call-ID: {header(req, 'Call-ID')}")
    lines.append(f"CSeq: {header(req, 'CSeq')}")
    lines.append(f"Contact: <sip:{phone.ext}@127.0.0.1:{phone.port}>")
    if body:
        lines.append("Content-Type: application/sdp")
    lines.append(f"Content-Length: {len(body.encode())}")
    phone.send("\r\n".join(lines) + "\r\n\r\n" + body)


def main():
    proc = subprocess.Popen(
        [sys.executable, os.path.join(ROOT, "server", "sip_server.py"),
         "--port", str(SERVER[1]), "--http-port", "18080"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        time.sleep(1.0)
        assert proc.poll() is None, "server exited early"
        a, b = Phone("1001"), Phone("1002")
        print("[1] register both phones")
        a.register()
        b.register()

        print("[2] 1001 calls 1002 through proxy")
        call_id = "call-test-1"
        a.request("INVITE", "sip:1002@127.0.0.1", call_id,
                  "<sip:1002@127.0.0.1>", body=a.sdp(40000))
        resp = a.recv()
        assert resp.startswith("SIP/2.0 100"), resp
        invite_at_b = b.recv()
        assert invite_at_b.startswith("INVITE sip:1002@"), invite_at_b
        assert "m=audio 40000" in invite_at_b
        print("  INVITE delivered to 1002 with SDP")
        respond(b, invite_at_b, 180)
        resp = a.recv()
        assert resp.startswith("SIP/2.0 180"), resp
        respond(b, invite_at_b, 200, body=b.sdp(40002))
        resp = a.recv()
        assert resp.startswith("SIP/2.0 200"), resp
        assert "m=audio 40002" in resp
        print("  180/200 relayed back to 1001")

        print("[3] ACK then BYE through proxy")
        a.request("ACK", "sip:1002@127.0.0.1", call_id,
                  f"<sip:1002@127.0.0.1>;tag={b.tag}")
        ack_at_b = b.recv()
        assert ack_at_b.startswith("ACK "), ack_at_b
        b.request("BYE", "sip:1001@127.0.0.1", call_id,
                  f"<sip:1001@127.0.0.1>;tag={a.tag}")
        bye_at_a = a.recv()
        assert bye_at_a.startswith("BYE "), bye_at_a
        respond(a, bye_at_a, 200)
        resp = b.recv()
        assert resp.startswith("SIP/2.0 200"), resp
        print("  ACK/BYE/200 all relayed")

        print("[4] call to unregistered extension -> 480")
        a.request("INVITE", "sip:1009@127.0.0.1", "call-test-2",
                  "<sip:1009@127.0.0.1>", body=a.sdp(40000))
        assert a.recv().startswith("SIP/2.0 100")
        resp = a.recv()
        assert resp.startswith("SIP/2.0 480"), resp
        print("  480 as expected")

        print("[5] echo extension 9999 + RTP reflection")
        rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        rtp.bind(("127.0.0.1", 0))
        rtp.settimeout(3)
        rtp_port = rtp.getsockname()[1]
        a.request("INVITE", "sip:9999@127.0.0.1", "call-echo",
                  "<sip:9999@127.0.0.1>", body=a.sdp(rtp_port))
        assert a.recv().startswith("SIP/2.0 100")
        assert a.recv().startswith("SIP/2.0 180")
        ok = a.recv()
        assert ok.startswith("SIP/2.0 200"), ok
        echo_port = int(re.search(r"m=audio (\d+)", ok).group(1))
        a.request("ACK", "sip:9999@127.0.0.1", "call-echo",
                  "<sip:9999@127.0.0.1>;tag=x")
        packet = bytes([0x80, 0x00, 0, 1, 0, 0, 0, 160, 1, 2, 3, 4]) + b"\xff" * 160
        rtp.sendto(packet, ("127.0.0.1", echo_port))
        echoed, _ = rtp.recvfrom(2048)
        assert echoed[12:] == b"\xff" * 160, echoed
        print(f"  echo answered, RTP reflected from port {echo_port}")
        a.request("BYE", "sip:9999@127.0.0.1", "call-echo",
                  "<sip:9999@127.0.0.1>;tag=x")
        assert a.recv().startswith("SIP/2.0 200")

        print("[6] HTTP status")
        import urllib.request
        status = urllib.request.urlopen("http://127.0.0.1:18080/status", timeout=3).read().decode()
        assert '"1001"' in status and '"1002"' in status, status
        print("  status lists both extensions")

        print("ALL TESTS PASSED")
    finally:
        proc.terminate()
        try:
            out, _ = proc.communicate(timeout=3)
            print("--- server log ---")
            print(out)
        except subprocess.TimeoutExpired:
            proc.kill()


if __name__ == "__main__":
    main()
