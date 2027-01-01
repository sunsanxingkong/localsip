#!/usr/bin/env python3
"""In-process protocol test: feeds raw SIP messages into the server's
dispatcher and checks what it would send back. No sockets needed for the
signalling path, so this runs anywhere. For a real UDP test on your LAN,
run test_sip.py instead."""
import hashlib
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "server"))
import sip_server  # noqa: E402


def md5(s):
    return hashlib.md5(s.encode()).hexdigest()


class Harness:
    def __init__(self):
        self.sent = []  # (addr, text)
        self.server = sip_server.SipServer(
            "127.0.0.1", 0, {"1001": "123456", "1002": "123456"},
            open_register=False, echo_ext="9999")
        self.server.port = 5060
        self.server.send = lambda data, addr: self.sent.append(
            (addr, data.decode() if isinstance(data, bytes) else data))
        self.server.local_ip_for = lambda addr: "127.0.0.1"

    def feed(self, text, addr):
        before = len(self.sent)
        self.server.dispatch(text.encode(), addr)
        return self.sent[before:]

    def last_to(self, addr):
        for a, text in reversed(self.sent):
            if a == addr:
                return text
        raise AssertionError(f"nothing sent to {addr}")


A = ("192.168.1.11", 5060)
B = ("192.168.1.12", 5060)


def req(method, uri, ext, addr, call_id, to, cseq=1, body="", extra=None):
    lines = [
        f"{method} {uri} SIP/2.0",
        f"Via: SIP/2.0/UDP {addr[0]}:{addr[1]};branch=z9hG4bK{method}{cseq}{ext};rport",
        "Max-Forwards: 70",
        f"From: <sip:{ext}@192.168.1.1>;tag=tag{ext}",
        f"To: {to}",
        f"Call-ID: {call_id}",
        f"CSeq: {cseq} {method}",
        f"Contact: <sip:{ext}@{addr[0]}:{addr[1]}>",
    ]
    if extra:
        lines.extend(extra)
    if body:
        lines.append("Content-Type: application/sdp")
    lines.append(f"Content-Length: {len(body.encode())}")
    return "\r\n".join(lines) + "\r\n\r\n" + body


def digest(ext, method, uri, challenge):
    nonce = re.search(r'nonce="([^"]+)"', challenge).group(1)
    realm = re.search(r'realm="([^"]+)"', challenge).group(1)
    ha1 = md5(f"{ext}:{realm}:123456")
    ha2 = md5(f"{method}:{uri}")
    resp = md5(f"{ha1}:{nonce}:00000001:cn:auth:{ha2}")
    return (f'Authorization: Digest username="{ext}", realm="{realm}", '
            f'nonce="{nonce}", uri="{uri}", response="{resp}", '
            f'qop=auth, nc=00000001, cnonce="cn", algorithm=MD5')


def register(h, ext, addr):
    uri = "sip:192.168.1.1"
    out = h.feed(req("REGISTER", uri, ext, addr, f"reg-{ext}",
                     f"<sip:{ext}@192.168.1.1>", extra=["Expires: 300"]), addr)
    assert out[0][1].startswith("SIP/2.0 401"), out
    out = h.feed(req("REGISTER", uri, ext, addr, f"reg-{ext}",
                     f"<sip:{ext}@192.168.1.1>", cseq=2, extra=["Expires: 300"],
                     ), addr)  # wrong: no auth again -> still 401
    assert out[0][1].startswith("SIP/2.0 401"), out
    challenge = out[0][1]
    text = req("REGISTER", uri, ext, addr, f"reg-{ext}",
               f"<sip:{ext}@192.168.1.1>", cseq=3, extra=["Expires: 300",
               digest(ext, "REGISTER", uri, challenge)])
    out = h.feed(text, addr)
    assert out[0][1].startswith("SIP/2.0 200"), out
    print(f"  {ext} registered (401 challenge + digest OK)")


def sdp(port):
    return ("v=0\r\no=- 1 1 IN IP4 192.168.1.11\r\ns=-\r\n"
            "c=IN IP4 192.168.1.11\r\nt=0 0\r\n"
            f"m=audio {port} RTP/AVP 0\r\na=rtpmap:0 PCMU/8000\r\n")


def response_to(request_text, status, tag, body=""):
    lines = [f"SIP/2.0 {status} {'Ringing' if status == 180 else 'OK'}"]
    for via in re.findall(r"^Via: (.+)$", request_text, re.M):
        lines.append(f"Via: {via.strip()}")
    frm = re.search(r"^From: (.+)$", request_text, re.M).group(1)
    to = re.search(r"^To: (.+)$", request_text, re.M).group(1)
    if ";tag=" not in to:
        to += f";tag={tag}"
    lines += [f"From: {frm}", f"To: {to}",
              "Call-ID: " + re.search(r"^Call-ID: (.+)$", request_text, re.M).group(1),
              "CSeq: " + re.search(r"^CSeq: (.+)$", request_text, re.M).group(1)]
    if body:
        lines.append("Content-Type: application/sdp")
    lines.append(f"Content-Length: {len(body.encode())}")
    return "\r\n".join(lines) + "\r\n\r\n" + body


def main():
    h = Harness()
    print("[1] register")
    register(h, "1001", A)
    register(h, "1002", B)
    assert set(h.server.registrations) == {"1001", "1002"}

    print("[2] wrong password is rejected")
    uri = "sip:192.168.1.1"
    out = h.feed(req("REGISTER", uri, "1001", A, "reg-bad",
                     "<sip:1001@192.168.1.1>", cseq=9, extra=["Expires: 300"]), A)
    challenge = out[0][1]
    bad = digest("1001", "REGISTER", uri, challenge).replace(
        re.search(r'response="([0-9a-f]+)"', digest("1001", "REGISTER", uri, challenge)).group(1),
        "0" * 32)
    out = h.feed(req("REGISTER", uri, "1001", A, "reg-bad",
                     "<sip:1001@192.168.1.1>", cseq=10,
                     extra=["Expires: 300", bad]), A)
    assert out[0][1].startswith("SIP/2.0 401"), out
    print("  bad digest -> 401")

    print("[3] INVITE 1001 -> 1002 proxied")
    invite = req("INVITE", "sip:1002@192.168.1.1", "1001", A, "call-1",
                 "<sip:1002@192.168.1.1>", body=sdp(40000))
    out = h.feed(invite, A)
    assert out[0][0] == A and out[0][1].startswith("SIP/2.0 100"), out
    fwd = [t for a, t in out if a == B]
    assert fwd and fwd[0].startswith("INVITE sip:1002@192.168.1.12:5060"), out
    assert "Record-Route:" in fwd[0] and "m=audio 40000" in fwd[0]
    invite_at_b = fwd[0]
    print("  100 Trying to caller, INVITE+SDP to callee")

    print("[4] 180/200 relayed back, our Via stripped")
    out = h.feed(response_to(invite_at_b, 180, "tag1002"), B)
    assert out and out[0][0] == A and out[0][1].startswith("SIP/2.0 180"), out
    assert out[0][1].count("Via:") == 1, out[0][1]
    out = h.feed(response_to(invite_at_b, 200, "tag1002", body=sdp(40002)), B)
    assert out[0][1].startswith("SIP/2.0 200") and "m=audio 40002" in out[0][1], out
    print("  ringing + answer SDP reached caller")

    print("[5] ACK / BYE in-dialog routing")
    out = h.feed(req("ACK", "sip:1002@192.168.1.1", "1001", A, "call-1",
                     "<sip:1002@192.168.1.1>;tag=tag1002", cseq=2), A)
    assert out and out[0][0] == B and out[0][1].startswith("ACK "), out
    out = h.feed(req("BYE", "sip:1001@192.168.1.1", "1002", B, "call-1",
                     "<sip:1001@192.168.1.1>;tag=tag1001", cseq=5), B)
    assert out and out[0][0] == A and out[0][1].startswith("BYE "), out
    bye_at_a = out[0][1]
    out = h.feed(response_to(bye_at_a, 200, "tag1001"), A)
    assert out and out[0][0] == B and out[0][1].startswith("SIP/2.0 200"), out
    print("  ACK to callee, BYE to caller, 200 back to callee")

    print("[6] unregistered callee -> 480, unregistered caller -> 403")
    out = h.feed(req("INVITE", "sip:1009@192.168.1.1", "1001", A, "call-2",
                     "<sip:1009@192.168.1.1>", body=sdp(40000)), A)
    assert any(t.startswith("SIP/2.0 480") for _, t in out), out
    out = h.feed(req("INVITE", "sip:1002@192.168.1.1", "1007",
                     ("192.168.1.99", 5060), "call-3",
                     "<sip:1002@192.168.1.1>", body=sdp(40000)),
                 ("192.168.1.99", 5060))
    assert any(t.startswith("SIP/2.0 403") for _, t in out), out
    print("  480 / 403 as expected")

    print("[7] echo extension answers with SDP, BYE stops it")
    out = h.feed(req("INVITE", "sip:9999@192.168.1.1", "1001", A, "call-echo",
                     "<sip:9999@192.168.1.1>", body=sdp(40000)), A)
    texts = [t for _, t in out]
    assert any(t.startswith("SIP/2.0 180") for t in texts), texts
    ok = [t for t in texts if t.startswith("SIP/2.0 200")][0]
    assert re.search(r"m=audio \d+ RTP/AVP 0", ok), ok
    assert "call-echo" in h.server.echo_sessions
    out = h.feed(req("BYE", "sip:9999@192.168.1.1", "1001", A, "call-echo",
                     "<sip:9999@192.168.1.1>;tag=x", cseq=2), A)
    assert out[0][1].startswith("SIP/2.0 200"), out
    assert "call-echo" not in h.server.echo_sessions
    print("  echo 200 + SDP, session cleaned on BYE")

    print("[8] OPTIONS / MESSAGE")
    out = h.feed(req("OPTIONS", "sip:192.168.1.1", "1001", A, "opt-1",
                     "<sip:192.168.1.1>"), A)
    assert out[0][1].startswith("SIP/2.0 200"), out
    msg = req("MESSAGE", "sip:1002@192.168.1.1", "1001", A, "msg-1",
              "<sip:1002@192.168.1.1>", body="hello",
              extra=["Content-Type: text/plain"])
    # body already counted; content-type duplicated is harmless for the test
    out = h.feed(msg, A)
    assert out and out[0][0] == B and out[0][1].startswith("MESSAGE "), out
    print("  OPTIONS 200, MESSAGE proxied")

    status = h.server.status()
    assert {r["extension"] for r in status["registered"]} == {"1001", "1002"}
    print("ALL LOGIC TESTS PASSED")


if __name__ == "__main__":
    main()
