"""Loopback media endpoint for the synthetic Link client. No camera or microphone."""
import base64
import hashlib
import hmac
import socket
import struct
from concurrent.futures import Future
from threading import Event, Thread

from musegadget.rtc import join, srtp, stun


class VideoPeer:
    def __init__(self):
        self.ended = []
        self.checking = Event()
        self.call = None

    def endpoint(self):
        assert self.call is None
        self.tcp = len(self.ended) in (0, 1, 4)
        self.edge = socket.socket(socket.AF_INET, socket.SOCK_STREAM if self.tcp else socket.SOCK_DGRAM)
        self.edge.settimeout(4)
        self.edge.bind(("127.0.0.1", 0))
        if self.tcp:
            self.edge.listen()
        return {"host": "127.0.0.1", "port": self.edge.getsockname()[1], "vip_type": "HATCH"}

    def admit(self, request):
        assert request["call_media_type"] == "video"
        self.call = request["call_id"]
        r = join._Reader(base64.b64decode(request["payload_b64"]))
        r.struct()
        offer = r.struct()[1]
        w = join._Writer()
        w.begin(2)
        w.binary(1, offer[2])
        w.binary(2, "127.0.0.1")
        w.end()
        answer = b"\0" + bytes(w.out) + b"\0"
        self.done = Future()
        self.hangup = Event()
        Thread(target=self._media, args=(offer[3], len(self.ended) == 2), daemon=True).start()
        return {"payload_b64": base64.b64encode(answer).decode()}

    def _media(self, credentials, send_bye):
        def response(packet):
            header = struct.pack("!HHI", stun.BINDING_SUCCESS, 24, stun.MAGIC) + packet[8:20]
            return header + stun._attr(stun.MESSAGE_INTEGRITY, hmac.new(credentials[3], header, hashlib.sha1).digest())

        try:
            with self.edge as edge:
                if self.tcp:
                    conn, _ = edge.accept()
                    with conn:
                        conn.settimeout(4)
                        with conn.makefile("rb") as inp:
                            while size := inp.read(2):
                                packet = inp.read(int.from_bytes(size, "big"))
                                if stun.is_stun(packet):
                                    if len(self.ended) == 4:
                                        self.checking.set()  # Hold ICE open until the caller hangs up.
                                        continue
                                    reply = response(packet)
                                    conn.sendall(len(reply).to_bytes(2, "big") + reply)
                else:
                    packet, addr = edge.recvfrom(4096)
                    edge.sendto(response(packet), addr)
                    if send_bye:
                        packet, addr = edge.recvfrom(4096)
                        assert stun.is_stun(packet)
                        session = srtp.SrtpSession(base64.b64decode(credentials[1]))
                        edge.sendto(session.protect_rtcp(bytes.fromhex("81cb0001000000c9")), addr)
                    assert self.hangup.wait(5), "No end-call after ICE"
            self.done.set_result(True)
        except Exception as exc:
            self.done.set_exception(exc)

    def end(self, request):
        assert request["call_id"] == self.call and self.call not in self.ended
        self.hangup.set()
        self.done.result(timeout=5)
        self.ended.append(self.call)
        self.call = None
        return {"ok": True}
