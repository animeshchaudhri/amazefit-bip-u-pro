#!/usr/bin/env python3
"""Watch voice gateway for Hermes Agent. Runs on the Hermes server (VPS), next to `hermes gateway`.

    watch --BLE--> phone (Gadgetbridge + Termux bridge) --HTTPS POST /watch/voice--> THIS --> Hermes API server
                                                                                       \\--> WhatsApp (mirror)

For every voice message:
  1. check the bearer token
  2. transcribe the Ogg/Opus audio (local faster-whisper, or any OpenAI-compatible /audio/transcriptions API)
  3. ask Hermes through its OpenAI-compatible API server (POST /v1/chat/completions, X-Hermes-Session-Id)
  4. answer the phone within WATCH_DEADLINE seconds with {"reply": "<short text for the watch>"};
     if Hermes is slower, answer "Working on it..." and keep waiting in the background
  5. post "you said / Hermes said" into the user's WhatsApp chat through a Hermes webhook route
     (deliver: whatsapp, deliver_only: true), so the conversation is also in WhatsApp

Only the standard library is required; local transcription needs `pip install faster-whisper`.
Configuration is by environment variables (see CONFIG below). Reference implementation: adapt freely.
"""
import base64
import collections
import datetime as dt
import hashlib
import hmac
import json
import os
import re
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# ----------------------------------------------------------------------------------------------- CONFIG
E = os.environ.get
WATCH_TOKEN = E("WATCH_TOKEN", "")                       # required: shared secret the phone sends
HOST, PORT = E("WATCH_HOST", "127.0.0.1"), int(E("WATCH_PORT", "8650"))
WATCH_DEADLINE = float(E("WATCH_DEADLINE", "25"))      # fallback; the app sends max_wait_seconds (default 28)
DEADLINE_MARGIN = 3.0                                   # answer this many seconds before the app stops waiting
WATCH_REPLY_BYTES = 580                                  # the app sends max 600 bytes; the watch shows ~630

HERMES_URL = E("HERMES_API_URL", "http://127.0.0.1:8642/v1/chat/completions")
HERMES_KEY = E("HERMES_API_KEY", "")                     # = API_SERVER_KEY in ~/.hermes/.env
HERMES_MODEL = E("HERMES_MODEL", "hermes-agent")
HERMES_SESSION = E("HERMES_SESSION_ID", "watch")         # one continuous conversation for the watch
HERMES_TIMEOUT = float(E("HERMES_TIMEOUT", "600"))
HISTORY_TURNS = int(E("WATCH_HISTORY_TURNS", "6"))

STT_URL = E("STT_URL", "")            # e.g. https://api.groq.com/openai/v1/audio/transcriptions ; empty = local
STT_KEY = E("STT_KEY", "")
STT_MODEL = E("STT_MODEL", "whisper-large-v3-turbo")
WHISPER_MODEL = E("WHISPER_MODEL", "base")             # local faster-whisper model: tiny/base/small/medium
WHISPER_LANGUAGE = None if E("WHISPER_LANGUAGE", "en") == "auto" else E("WHISPER_LANGUAGE", "en")  # "auto" = detect (unreliable on short clips)

MIRROR_URL = E("MIRROR_URL", "http://127.0.0.1:8644/webhooks/watch-mirror")
MIRROR_SECRET = E("MIRROR_SECRET", "")                  # route secret; empty = don't mirror to WhatsApp

SYSTEM_PROMPT = E("WATCH_SYSTEM_PROMPT", (
    "The user is talking to you through the microphone of their smartwatch. Their message is a speech-to-text "
    "transcript and may contain recognition errors; interpret it sensibly. The watch screen is small: start your "
    "answer with a plain-text paragraph of at most 4 short sentences (under 550 characters) that answers the "
    "question on its own. Only if more detail is genuinely useful, add it after a blank line (it is delivered to "
    "their WhatsApp chat, not the watch). No markdown and no emoji in the first paragraph."))


def log(msg):
    print(f"{dt.datetime.now():%Y-%m-%d %H:%M:%S}  {msg}", flush=True)


# ------------------------------------------------------------------------------------------ transcription
_whisper, _whisper_lock = None, threading.Lock()


def _multipart(fields, file_field, filename, data, mime):
    boundary = uuid.uuid4().hex
    out = bytearray()
    for k, v in fields.items():
        out += f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
    out += (f'--{boundary}\r\nContent-Disposition: form-data; name="{file_field}"; filename="{filename}"\r\n'
            f'Content-Type: {mime}\r\n\r\n').encode() + data + f"\r\n--{boundary}--\r\n".encode()
    return bytes(out), f"multipart/form-data; boundary={boundary}"


def transcribe(ogg_bytes):
    if STT_URL:                                           # OpenAI-compatible API (OpenAI, Groq, ...)
        fields = {"model": STT_MODEL, "response_format": "json"}
        if WHISPER_LANGUAGE:
            fields["language"] = WHISPER_LANGUAGE
        body, ctype = _multipart(fields, "file", "watch.ogg", ogg_bytes, "audio/ogg")
        req = urllib.request.Request(STT_URL, data=body, method="POST",
                                     headers={"Content-Type": ctype, "Authorization": f"Bearer {STT_KEY}"})
        return json.loads(urllib.request.urlopen(req, timeout=30).read())["text"].strip()

    global _whisper                                       # local faster-whisper (reads Ogg/Opus directly)
    with _whisper_lock:
        if _whisper is None:
            from faster_whisper import WhisperModel
            log(f"loading faster-whisper '{WHISPER_MODEL}' (first time downloads it)")
            _whisper = WhisperModel(WHISPER_MODEL, device="cpu", compute_type="int8")
        with tempfile.NamedTemporaryFile(suffix=".ogg", delete=False) as f:
            f.write(ogg_bytes)
        try:
            segments, _ = _whisper.transcribe(f.name, language=WHISPER_LANGUAGE, beam_size=1, vad_filter=True)
            return " ".join(s.text.strip() for s in segments).strip()
        finally:
            os.unlink(f.name)


# ---------------------------------------------------------------------------------------- Hermes (API)
_history = collections.deque(maxlen=HISTORY_TURNS * 2)
_history_lock = threading.Lock()


def ask_hermes(text):
    with _history_lock:
        messages = [{"role": "system", "content": SYSTEM_PROMPT}, *_history, {"role": "user", "content": text}]
    body = json.dumps({"model": HERMES_MODEL, "messages": messages, "stream": False}).encode()
    req = urllib.request.Request(HERMES_URL, data=body, method="POST", headers={
        "Content-Type": "application/json", "Authorization": f"Bearer {HERMES_KEY}",
        "X-Hermes-Session-Id": HERMES_SESSION})
    answer = json.loads(urllib.request.urlopen(req, timeout=HERMES_TIMEOUT).read())["choices"][0]["message"]["content"]
    answer = (answer or "").strip()
    with _history_lock:
        _history.extend([{"role": "user", "content": text}, {"role": "assistant", "content": answer}])
    return answer


def watch_text(answer):
    """First paragraph, markdown stripped, cut at a sentence end to what the watch shows."""
    first = re.split(r"\n\s*\n", answer.strip(), maxsplit=1)[0]
    first = re.sub(r"[*_`#>]+", "", first)
    first = re.sub(r"\s+", " ", first).strip() or "(empty answer)"
    data = first.encode("utf-8")
    if len(data) <= WATCH_REPLY_BYTES:
        return first
    cut = data[:WATCH_REPLY_BYTES - 3].decode("utf-8", "ignore")
    end = max(cut.rfind(". "), cut.rfind("? "), cut.rfind("! "))
    return cut[:end + 1] if end > len(cut) // 2 else cut.rstrip() + "..."


# -------------------------------------------------------------------------------------- WhatsApp mirror
def mirror(text):
    """Send text to the user's WhatsApp chat via a Hermes webhook route (deliver: whatsapp, deliver_only)."""
    if not MIRROR_SECRET:
        return
    body = json.dumps({"text": text}).encode()
    ts = str(int(time.time()))
    sig = hmac.new(MIRROR_SECRET.encode(), ts.encode() + b"." + body, hashlib.sha256).hexdigest()
    req = urllib.request.Request(MIRROR_URL, data=body, method="POST", headers={
        "Content-Type": "application/json", "X-Webhook-Timestamp": ts, "X-Webhook-Signature-V2": sig})
    try:
        urllib.request.urlopen(req, timeout=30).read()
    except Exception as e:
        log(f"WhatsApp mirror failed: {e}")


# ------------------------------------------------------------------------------------------ HTTP server
class Handler(BaseHTTPRequestHandler):
    def _send(self, code, obj):
        out = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def do_GET(self):
        self._send(200, {"ok": True}) if self.path == "/health" else self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/watch/voice":
            return self._send(404, {"error": "not found"})
        if not hmac.compare_digest(self.headers.get("Authorization", ""), f"Bearer {WATCH_TOKEN}"):
            return self._send(401, {"error": "bad token"})
        t0 = time.monotonic()
        try:
            event = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))))
            ogg = base64.b64decode(event["audio_ogg_base64"])
        except Exception:
            return self._send(400, {"error": "expected JSON with audio_ogg_base64"})

        try:
            deadline = max(3.0, float(event["max_wait_seconds"]) - DEADLINE_MARGIN)
        except (KeyError, TypeError, ValueError):
            deadline = WATCH_DEADLINE

        try:
            text = transcribe(ogg)
        except Exception as e:
            log(f"transcription failed: {e}")
            return self._send(200, {"reply": "Sorry, transcription failed"})
        log(f"heard ({event.get('audio_seconds')} s, {time.monotonic() - t0:.1f} s to transcribe): {text!r}")
        if not text:
            return self._send(200, {"reply": "I didn't catch that", "transcript": ""})

        done, result = threading.Event(), {}

        def work():
            try:
                result["answer"] = ask_hermes(text)
            except Exception as e:
                result["error"] = str(e)
                log(f"Hermes call failed: {e}")
            done.set()
            if "answer" in result:
                mirror(f"⌚ {text}\n\n{result['answer']}")
            else:
                mirror(f"⌚ {text}\n\n(Hermes failed: {result['error']})")

        threading.Thread(target=work, daemon=True).start()
        if done.wait(max(1.0, deadline - (time.monotonic() - t0))) and "answer" in result:
            reply = watch_text(result["answer"])
        elif "error" in result:
            reply = "Hermes had an error - check WhatsApp"
        else:
            reply = "Working on it, the answer is coming in WhatsApp"
        log(f"watch reply after {time.monotonic() - t0:.1f} s: {reply!r}")
        self._send(200, {"reply": reply, "transcript": text})

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    if not WATCH_TOKEN:
        raise SystemExit("Set WATCH_TOKEN (e.g. `python -c \"import secrets; print(secrets.token_urlsafe(32))\"`).")
    log(f"watch gateway on http://{HOST}:{PORT}/watch/voice -> {HERMES_URL} (session {HERMES_SESSION!r}); "
        f"STT: {STT_URL or 'local faster-whisper ' + WHISPER_MODEL}; WhatsApp mirror: {'on' if MIRROR_SECRET else 'off'}")
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
