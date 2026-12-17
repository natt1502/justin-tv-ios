import io
import json
import socket
import threading
import time
import urllib.request
import wave
from http.server import ThreadingHTTPServer
from pathlib import Path

import numpy as np
from vieneu_dub_server import VieNeuEngine, make_handler, start_udp_discovery


def main() -> None:
    http_port = 18765
    udp_port = 18766
    engine = VieNeuEngine("v3turbo", "fp32", "Hải Đăng", Path(__file__).resolve().parent / "voices")
    stop_event = threading.Event()
    start_udp_discovery(udp_port, http_port, engine.default_voice, stop_event)
    server = ThreadingHTTPServer(("127.0.0.1", http_port), make_handler(engine))
    th = threading.Thread(target=server.serve_forever, daemon=True)
    th.start()

    try:
        # 1. UDP Discovery
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(2.0)
        sock.sendto(b"JUSTIN_VIENEU_DISCOVER", ("127.0.0.1", udp_port))
        msg, _ = sock.recvfrom(512)
        sock.close()
        assert msg.startswith(b"JUSTIN_VIENEU_OK|18765|"), f"Bad UDP reply: {msg!r}"
        print("[PASS] UDP discovery:", msg.decode("utf-8"))

        # 2. /health & /voices
        with urllib.request.urlopen(f"http://127.0.0.1:{http_port}/health", timeout=5) as resp:
            health = json.loads(resp.read().decode("utf-8"))
        assert health["ok"] is True and health["sampleRate"] > 0 and len(health["voices"]) >= 10
        print("[PASS] /health:", health["engine"], health["sampleRate"], "Hz")

        with urllib.request.urlopen(f"http://127.0.0.1:{http_port}/voices", timeout=5) as resp:
            voices = json.loads(resp.read().decode("utf-8"))
        assert "Hải Đăng" in voices["voices"] and "Mai Anh" in voices["voices"]
        print("[PASS] /voices count:", len(voices["voices"]))

        # 3. POST /tts synth
        req = urllib.request.Request(
            f"http://127.0.0.1:{http_port}/tts",
            data=json.dumps({"text": "Xin chào, đây là giọng thuyết minh VieNeu trên Justin TV.", "voice": "Hải Đăng"}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=30) as resp:
            wav_bytes = resp.read()
            cache_hit_1 = resp.headers.get("X-Cache-Hit")
            dur_ms = int(resp.headers.get("X-Audio-Duration-Ms", "0"))
        assert wav_bytes[:4] == b"RIFF" and wav_bytes[8:12] == b"WAVE"
        with wave.open(io.BytesIO(wav_bytes), "rb") as wf:
            assert wf.getnchannels() == 1 and wf.getsampwidth() == 2 and wf.getframerate() > 0
            samples = np.frombuffer(wf.readframes(wf.getnframes()), dtype=np.int16)
            max_abs = int(np.max(np.abs(samples)))
        assert dur_ms > 400 and max_abs > 100, f"Invalid audio dur={dur_ms} max_abs={max_abs}"
        print(f"[PASS] /tts cold synth: {len(wav_bytes)} bytes, {dur_ms}ms, max_abs={max_abs}, hit={cache_hit_1}")

        # 4. POST /tts cache hit < 50ms
        t0 = time.perf_counter()
        with urllib.request.urlopen(req, timeout=5) as resp2:
            _ = resp2.read()
            cache_hit_2 = resp2.headers.get("X-Cache-Hit")
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        assert cache_hit_2 == "1" and elapsed_ms < 50.0, f"Expected fast cache hit, got hit={cache_hit_2} in {elapsed_ms:.1f}ms"
        print(f"[PASS] /tts LRU cache hit in {elapsed_ms:.1f}ms")
    finally:
        stop_event.set()
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
