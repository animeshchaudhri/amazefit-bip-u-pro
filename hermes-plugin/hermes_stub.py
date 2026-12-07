#!/usr/bin/env python3
"""Stand-in for the Hermes agent: receives watch voice messages and answers with a reply for the watch.

Run:  .venv\\Scripts\\python.exe hermes_stub.py
Then: watch_voice.py --webhook http://127.0.0.1:8765/watch --embed-audio

Hermes replaces this with its own endpoint that follows the same contract (see HERMES_INTEGRATION.md).
"""
import base64
import datetime as dt
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        event = json.loads(body or b"{}")
        audio = event.pop("audio_wav_base64", None)
        size = len(base64.b64decode(audio)) if audio else 0
        print(f"{dt.datetime.now():%H:%M:%S} got {event.get('type')} "
              f"({event.get('audio_seconds')} s, embedded wav {size} bytes): {json.dumps(event)}", flush=True)
        reply = f"Hermes stub heard {event.get('audio_seconds', 0):.0f}s of audio"
        out = json.dumps({"reply": reply}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


if __name__ == "__main__":
    print("Hermes stub listening on http://127.0.0.1:8765/watch", flush=True)
    ThreadingHTTPServer(("127.0.0.1", 8765), Handler).serve_forever()
