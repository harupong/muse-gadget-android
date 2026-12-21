"""Range-response fixtures for the cache test in LocalAvatar.kt."""
import json


class AvatarPeer:
    def __init__(self, send, response):
        self.send = send
        self.response = response
        self.rev = 0

    def request(self, sid, req):
        from musegadget.noise.envelope import ApplicationResponse, Header, ServiceFrame

        assert req.verb == "GET"
        identity = "/api/gadget/identity"
        if req.path == identity:
            self.rev += 1
            url = f"{identity}/avatar?id={self.rev}"
            result = {"updated_ms": self.rev, "avatar": {"video_variants": {"idle": {"light": url}}}}
            self.response(sid, json.dumps({"ok": True, "result": result}).encode())
            return
        assert req.path == f"{identity}/avatar?id={self.rev}"
        asked, = [h.value for h in req.headers if h.key == "Range"]
        start, end = map(int, asked.removeprefix("bytes=").split("-"))
        assert end - start < 262144 and end < 8388608
        if self.rev == 1:
            self.response(sid, b"original")
            return
        total = {2: 8388609, 3: 7, 4: 6, 5: 7, 6: 290000, 7: 290000, 8: 8388608}[self.rev]
        if self.rev == 6 and start:
            total += 1
        end = min(end, total - 1)
        body = bytes([1 + start // 262144]) * (end - start + 1)
        tag = '"changed"' if self.rev == 7 and start else '"original"'
        headers = [Header("ETag", tag)]
        if self.rev != 4:
            first = 1 if self.rev == 5 else start
            headers.append(Header("Content-Range", f"bytes {first}-{end}/{total}"))
        if self.rev == 3:
            body = body[:-1]
        self.send(ServiceFrame.response(sid, ApplicationResponse(status=206, body=body, headers=headers, end_body=True)))
