"""Exercise the public Link client with a loopback VM and synthetic data."""

import json
from concurrent.futures import Future
from threading import Thread

from websockets.sync.server import serve


def verify_link(kt):
    from musegadget.noise.envelope import ApplicationResponse, BodyChunk, Header, ServiceFrame
    from musegadget.noise.framing import NoiseFrameDecoder, encode_noise_frames
    from musegadget.noise.noise_xx import NoiseXXResponder
    from musegadget.noise.transport import decode_request_envelope, encode_response_envelope

    completed = Future()

    def peer(ws):
        try:
            handshake = NoiseXXResponder()
            handshake.initialize()
            ws.send(handshake.read_message1_and_write_message2(ws.recv(timeout=5)))
            handshake.read_message3(ws.recv(timeout=5))
            tx, rx = handshake.split()
            decoder = NoiseFrameDecoder()

            def send(frame):
                for piece in encode_noise_frames(encode_response_envelope(frame)):
                    ws.send(tx.encrypt_with_ad(b"", piece))

            def response(sid, data=b"", end=True):
                send(ServiceFrame.response(sid, ApplicationResponse(status=200, body=data, end_body=end)))

            def chunk(sid, data, end=False):
                send(ServiceFrame.body_chunk(sid, BodyChunk(data, end)))

            def control(message):
                raw = json.dumps(message).encode()
                chunk(paths["/api/gadget/control"], len(raw).to_bytes(4, "little") + raw)

            paths = {}
            results = set()
            tts = None
            while True:
                raw = decoder.decode(rx.decrypt_with_ad(b"", ws.recv(timeout=8)))
                if raw is None:
                    continue
                frame = decode_request_envelope(raw)
                sid = frame.stream_id
                if frame.kind == "request":
                    req = frame.value
                    path = req.path
                    paths[path] = sid
                    if path == "/api/gadget/control":
                        response(sid, end=False)
                    elif path == "/api/gadget/me":
                        response(sid, b'{"result":{"muse_name":"Test"}}')
                    elif path == "/fs/raw/a%20b.mp3":
                        assert Header("Range", "bytes=0-524287") in req.headers
                        send(ServiceFrame.response(sid, ApplicationResponse(status=206, body=b"test ",
                             headers=[Header("Content-Range", "bytes 0-9/10")])))
                        chunk(sid, b"audio", True)
                    elif path == "/chat/subscribe":
                        assert req.verb == "POST"
                    elif path == "/chat/stream":
                        assert json.loads(req.body) == {"message": "Hello", "session_id": "thread",
                                                        "device_id": "gadget-123456", "output_modality": "voice"}
                        events = [
                            ("delta.message_start", {"reply_to_message_id": "note"}),
                            ("delta.text_append", {"text": "draft"}),
                            ("delta.message_done", {"display_text": "答え"}),
                            ("task.status", {"status": "completed", "reply_to_message_id": "note"}),
                        ]
                        data = b"".join(json.dumps({"type": "event", "event": name, "payload": {
                            "message_id": "r 1", "session_id": "thread", **payload}},
                            ensure_ascii=False).encode() + b"\n" for name, payload in events)
                        cut = data.index("答".encode()) + 1
                        chunk(paths["/chat/subscribe"], data[:cut])
                        response(sid, b'{"result":{"session_id":"thread","message_id":"note","is_thread":true}}')
                        chunk(paths["/chat/subscribe"], data[cut:])
                    elif path.startswith("/chat/history?session_id=thread&"):
                        shared = {"session_id": "thread", "is_thread": True, "chat_context": {"device_id": "gadget-123456"},
                                  "metadata": {"root_message_execution_id": "root"}}
                        rows = [{"payload": dict(shared, role="user", message_id="note")},
                                {"payload": dict(shared, role="assistant", message_id="r 1", status="completed",
                                                 display_text_ready=True, display_text="答え [[hatch_widget:x]]")}]
                        response(sid, json.dumps({"result": {"chat_events": rows}}).encode())
                    elif path == "/api/voice/tts-stream?message_id=r%201":
                        tts = sid
                    else:
                        raise AssertionError(path)
                elif frame.kind == "body_chunk" and sid == paths.get("/chat/subscribe"):
                    assert json.loads(frame.value.data) == {"session_id": "thread"} and frame.value.end_body
                    response(sid, end=False)
                elif frame.kind == "body_chunk" and sid == paths["/api/gadget/control"]:
                    data = frame.value.data
                    assert int.from_bytes(data[:4], "little") == len(data) - 4
                    msg = json.loads(data[4:])
                    if msg["method"] == "link.register":
                        assert msg["params"]["commands_v2"]["test.echo"]["timeout_ms"] == 35000
                        assert msg["params"]["commands_v2"]["sound.play"]["timeout_ms"] == 60000
                        control({"id": msg["id"], "ok": True})
                        for command, args in [("test.echo", {"text": "ok", "unknown": 1}), ("device.guide", {}),
                                              ("sound.play", {"path": "a b.mp3"}), ("file.read", {})]:
                            control({"method": "link.invoke", "id": command, "command": command, "params": args})
                    elif msg["method"] == "link.error_report":
                        assert msg["report"]["consecutive_count"] == 1 and "crash" not in results
                        results.add("crash")
                    else:
                        assert msg["method"] == "link.result"
                        cmd = msg["id"]
                        if cmd == "test.echo":
                            assert msg["payload"] == {"text": "ok"}
                        elif cmd == "device.guide":
                            assert msg["payload"]["capabilities"]["audio"]
                        elif cmd == "sound.play":
                            assert msg["payload"] == {"queued": True, "duration_ms": 42, "truncated": False, "bytes": 10}
                        else:
                            assert cmd == "file.read" and not msg["ok"]
                        results.add(cmd)
                if tts and len(results) == 5:
                    response(tts, b"MP", False)
                    chunk(tts, b"3", True)
                    completed.set_result(True)
                    for _ in ws:
                        pass
                    return
        except Exception as exc:
            if not completed.done():
                completed.set_exception(exc)

    with serve(peer, "127.0.0.1", 0) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            try:
                actual = kt.call("local_link", {"port": server.socket.getsockname()[1]})
            except Exception:
                if completed.done() and completed.exception() is not None:
                    raise completed.exception()
                raise
            completed.result(timeout=5)
            assert actual == {"reply": "答え", "tts": "MP3"}, actual
        finally:
            server.shutdown()
            thread.join(timeout=5)
    print("PASS: Link registration, crash, guide, commands, sound, chat subscription/history and TTS over Noise")
