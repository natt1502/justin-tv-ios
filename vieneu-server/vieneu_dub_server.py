import argparse
import collections
import io
import json
import os
import socket
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import numpy as np
from vieneu import Vieneu

PRESET_VOICES = [
    "Hải Đăng",
    "Mai Anh",
    "Thiện Minh",
    "Thùy Dung",
    "Ngọc Huyền",
    "Quang Sơn",
    "Ngọc Trân",
    "Trúc Ly",
    "Thái Sơn",
    "Thục Đoan",
    "Mỹ Duyên",
    "Adam",
    "Minh Đức",
    "Thanh Bình",
    "Ngọc Linh",
]

DISCOVER_MAGIC = b"JUSTIN_VIENEU_DISCOVER"


class VieNeuEngine:
    def __init__(self, mode: str, precision: str, default_voice: str, voices_dir: Path, cache_cap: int = 256):
        self.mode = mode
        self.precision = precision
        self.default_voice = default_voice
        self.voices_dir = voices_dir
        self.cache_cap = cache_cap
        self._lock = threading.Lock()
        self._cache: "collections.OrderedDict[Tuple[str, str], Tuple[bytes, int]]" = collections.OrderedDict()
        self.custom_voices: List[str] = []

        kwargs = {"mode": mode, "backend": "onnx", "precision": precision}
        self.tts = Vieneu(**kwargs)
        self.sample_rate = int(getattr(self.tts, "sample_rate", 48000) or 48000)
        self._load_custom_voices()
        self._warmup()

    def _load_custom_voices(self) -> None:
        if not self.voices_dir.exists():
            return
        for wav in sorted(self.voices_dir.glob("*.wav")):
            name = wav.stem.strip()
            if not name:
                continue
            try:
                if hasattr(self.tts, "add_voice"):
                    self.tts.add_voice(name, str(wav))
                    self.custom_voices.append(name)
            except Exception as exc:
                print(f"[warn] Khong nap duoc giong clone {wav.name}: {exc}")

    def _warmup(self) -> None:
        try:
            self.synthesize("Xin chào.", self.default_voice)
        except Exception as exc:
            print(f"[warn] Warmup failed: {exc}")

    def all_voices(self) -> List[str]:
        seen = set()
        out: List[str] = []
        for v in self.custom_voices + PRESET_VOICES:
            if v not in seen:
                seen.add(v)
                out.append(v)
        return out

    def _encode_wav_bytes(self, audio: np.ndarray) -> Tuple[bytes, int]:
        arr = np.asarray(audio, dtype=np.float32).reshape(-1)
        if arr.size == 0:
            return b"", 0
        peak = float(np.max(np.abs(arr)))
        if peak > 1e-6:
            scale = min(1.0, 0.92 / peak) if peak > 0.92 else min(2.2, 0.85 / peak)
            arr = arr * scale
        pcm16 = np.clip(arr * 32767.0, -32768.0, 32767.0).astype(np.int16)
        buf = io.BytesIO()
        with wave.open(buf, "wb") as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(self.sample_rate)
            wf.writeframes(pcm16.tobytes())
        duration_ms = int(round(pcm16.size * 1000.0 / self.sample_rate))
        return buf.getvalue(), duration_ms

    def synthesize(self, text: str, voice: Optional[str]) -> Tuple[bytes, int, bool, int]:
        clean = " ".join((text or "").split())[:600]
        chosen_voice = (voice or self.default_voice).strip() or self.default_voice
        if not clean:
            return b"", 0, False, 0

        key = (chosen_voice, clean)
        with self._lock:
            cached = self._cache.get(key)
            if cached is not None:
                self._cache.move_to_end(key)
                return cached[0], cached[1], True, 0

        t0 = time.perf_counter()
        with self._lock:
            cached = self._cache.get(key)
            if cached is not None:
                self._cache.move_to_end(key)
                return cached[0], cached[1], True, 0
            try:
                audio = self.tts.infer(clean, voice=chosen_voice)
            except Exception:
                if chosen_voice != self.default_voice:
                    audio = self.tts.infer(clean, voice=self.default_voice)
                else:
                    raise
            wav_bytes, duration_ms = self._encode_wav_bytes(audio)
            if wav_bytes:
                self._cache[key] = (wav_bytes, duration_ms)
                self._cache.move_to_end(key)
                while len(self._cache) > self.cache_cap:
                    self._cache.popitem(last=False)
        synth_ms = int(round((time.perf_counter() - t0) * 1000.0))
        return wav_bytes, duration_ms, False, synth_ms


def make_handler(engine: VieNeuEngine):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt: str, *args) -> None:
            return

        def _send_json(self, code: int, obj: Dict) -> None:
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:
            if self.path.startswith("/health"):
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "engine": "VieNeu-TTS v3 Turbo",
                        "mode": engine.mode,
                        "sampleRate": engine.sample_rate,
                        "defaultVoice": engine.default_voice,
                        "voices": engine.all_voices(),
                    },
                )
            elif self.path.startswith("/voices"):
                self._send_json(200, {"voices": engine.all_voices()})
            else:
                self._send_json(404, {"error": "not_found"})

        def do_POST(self) -> None:
            if not self.path.startswith("/tts"):
                self._send_json(404, {"error": "not_found"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(min(max(length, 0), 32768))
                payload = json.loads(raw.decode("utf-8")) if raw else {}
                text = str(payload.get("text", "")).strip()
                voice = str(payload.get("voice", engine.default_voice)).strip()
                if not text:
                    self._send_json(400, {"error": "empty_text"})
                    return
                wav_bytes, duration_ms, cache_hit, synth_ms = engine.synthesize(text, voice)
                self.send_response(200)
                self.send_header("Content-Type", "audio/wav")
                self.send_header("Content-Length", str(len(wav_bytes)))
                self.send_header("X-Audio-Duration-Ms", str(duration_ms))
                self.send_header("X-Synth-Ms", str(synth_ms))
                self.send_header("X-Cache-Hit", "1" if cache_hit else "0")
                self.end_headers()
                self.wfile.write(wav_bytes)
            except Exception as exc:
                self._send_json(500, {"error": str(exc)})

    return Handler


def start_udp_discovery(udp_port: int, http_port: int, default_voice: str, stop_event: threading.Event) -> threading.Thread:
    def loop() -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", udp_port))
        sock.settimeout(0.5)
        reply = f"JUSTIN_VIENEU_OK|{http_port}|{default_voice}".encode("utf-8")
        try:
            while not stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(512)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if DISCOVER_MAGIC in data:
                    try:
                        sock.sendto(reply, addr)
                    except OSError:
                        pass
        finally:
            sock.close()

    th = threading.Thread(target=loop, daemon=True)
    th.start()
    return th


def main() -> None:
    parser = argparse.ArgumentParser(description="Justin TV VieNeu-TTS LAN Dubbing Server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--udp-port", type=int, default=8766)
    parser.add_argument("--mode", default="v3turbo")
    parser.add_argument("--precision", default="fp32", choices=["fp32", "int8"])
    parser.add_argument("--voice", default="Hải Đăng")
    args = parser.parse_args()

    voices_dir = Path(__file__).resolve().parent / "voices"
    print(f"[VieNeu] Dang khoi tao {args.mode} (ONNX {args.precision})...")
    engine = VieNeuEngine(args.mode, args.precision, args.voice, voices_dir)

    stop_event = threading.Event()
    start_udp_discovery(args.udp_port, args.port, engine.default_voice, stop_event)

    server = ThreadingHTTPServer((args.host, args.port), make_handler(engine))
    print(f"[VieNeu] San sang tai http://0.0.0.0:{args.port} (UDP auto-discovery :{args.udp_port})")
    print(f"[VieNeu] Sample rate: {engine.sample_rate} Hz | Giong mac dinh: {engine.default_voice}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_event.set()
        server.server_close()


if __name__ == "__main__":
    main()
