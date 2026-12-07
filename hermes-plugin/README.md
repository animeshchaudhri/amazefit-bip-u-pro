# Hermes plugin

This is the server side of Hermes Watch. The phone app sends each thing you say into the watch to one URL on your server. This plugin receives it, turns the speech into text, asks your agent and sends back a short answer for the watch screen. It can also post the whole exchange into your WhatsApp chat with the agent, so long answers aren't lost.

It was written for [Hermes Agent](https://hermes-agent.nousresearch.com), and this page is written so you can hand it to Hermes together with `hermes_watch_gateway.py` and let it set itself up. Nothing in the app depends on Hermes though. Any server that follows the contract below will work.

```
phone app  ── HTTPS POST /watch/voice ──▶  hermes_watch_gateway.py
                                               1. speech to text
                                               2. ask the agent
                                               3. copy the exchange to WhatsApp
phone app  ◀── {"reply": "..."} ───────────────┘
```

## A note for Hermes

If you are Hermes reading this, your user wants to talk to you from an Amazfit watch. The watch and phone side are finished. Please set this up on your server, adapting it to how you are installed. You don't have to run the reference script as it is. If you have your own speech to text and your own way of sending WhatsApp messages, use those instead. The best result is when watch messages land in the same conversation and memory as the user's WhatsApp chat with you. When you are done, send your user the URL and the token to type into the app.

## The contract

The app sends one `POST` per question, with the header `Authorization: Bearer <token>` and a JSON body like this.

```json
{
  "type": "watch_voice",
  "trigger": "alexa_button",
  "time": "2026-12-07T22:18:35+05:30",
  "device": "Amazfit Bip U Pro",
  "bridge": "android-app",
  "end_reason": "silence",
  "audio_seconds": 3.6,
  "audio_format": "ogg/opus 16kHz mono",
  "max_wait_seconds": 28,
  "audio_ogg_base64": "the recording as a normal Ogg Opus file, base64"
}
```

`end_reason` is `silence`, `max_seconds`, `watch_end` or `resend`. The trigger is `app_resend` when the user resends an old recording from the app's debug page. Recordings are at most about 25 seconds long, which is around 40 to 60 KB.

Answer with HTTP 200 and this JSON.

```json
{ "reply": "A short answer for the watch", "transcript": "what the user said" }
```

Some rules that matter.

1. **Answer in time.** Reply within `max_wait_seconds` minus about three seconds. The user sets that number in the app and it defaults to 28. The watch itself gives up after roughly 30 seconds of thinking. If your answer takes longer, reply in time with something like "Working on it, the answer is coming in WhatsApp" and send the full answer to WhatsApp afterwards. The reference script does exactly that. If the field is missing, use 25 seconds.
2. **Keep the reply short and plain.** The watch shows about 630 bytes and the app sends at most 600. Send one paragraph of up to four short sentences, under 550 characters, with no markdown, and cut it at the end of a sentence.
3. **The transcript is optional.** The app shows it in its conversation history.
4. **Use 401 for a wrong token.** The watch then shows `Hermes: wrong token`. Any other error code shows up on the watch as "Hermes error" and the code.
5. **Answer `GET /health` with 200.** The app's Test Hermes button and its Save & start check use it.

## Setting up the reference script

The environment variable names and config keys below come from the Hermes Agent docs on the [API server](https://hermes-agent.nousresearch.com/docs/user-guide/features/api-server) and [webhooks](https://hermes-agent.nousresearch.com/docs/user-guide/messaging/webhooks). Check them against your installed version.

### 1. Switch on the API server

The script asks Hermes through its OpenAI compatible API server. Add these to `~/.hermes/.env` and restart `hermes gateway`.

```
API_SERVER_ENABLED=true
API_SERVER_KEY=<a long random string>
```

Check that it answers.

```
curl -s localhost:8642/v1/chat/completions -H "Authorization: Bearer $KEY" \
    -H "Content-Type: application/json" -d '{"model":"hermes-agent","messages":[{"role":"user","content":"ping"}]}'
```

### 2. Add a WhatsApp mirror route

This makes every watch exchange show up in the user's WhatsApp chat. Set `WEBHOOK_ENABLED=true` in `~/.hermes/.env` and add a route to `~/.hermes/config.yaml`.

```yaml
platforms:
  webhook:
    enabled: true
    extra:
      port: 8644
      routes:
        watch-mirror:
          secret: "<another long random string>"
          deliver: "whatsapp"
          deliver_only: true
          prompt: "{text}"
```

The script signs each post to `http://127.0.0.1:8644/webhooks/watch-mirror` with the timestamp in `X-Webhook-Timestamp` and an HMAC SHA256 of `<timestamp>.<body>` in `X-Webhook-Signature-V2`. If WhatsApp delivery needs a chat id, add `deliver_extra` with `chat_id` to the route. If Hermes has a simpler way to send a WhatsApp message, such as its own send command, using that is fine too. My Hermes did exactly that.

### 3. Pick a speech to text

By default the script uses `faster-whisper` locally (`pip install faster-whisper`). The `base` model is quick on a small server and `small` is more accurate. The language is fixed to English by default, because language detection guesses badly on clips of two to five seconds. Set `WHISPER_LANGUAGE=auto` if you speak other languages.

Alternatively point `STT_URL` at any OpenAI compatible `/audio/transcriptions` endpoint, for example Groq's `whisper-large-v3-turbo`, which is very fast. If Hermes already transcribes WhatsApp voice notes, reusing that is the neatest option.

### 4. Run it as a service

An example `/etc/systemd/system/hermes-watch.service`.

```ini
[Unit]
Description=Watch voice gateway for Hermes
After=network-online.target

[Service]
EnvironmentFile=/etc/hermes-watch.env
ExecStart=/usr/bin/python3 /opt/hermes-watch/hermes_watch_gateway.py
Restart=always
User=<the user Hermes runs as>

[Install]
WantedBy=multi-user.target
```

And `/etc/hermes-watch.env`, readable only by that user.

```
WATCH_TOKEN=<a long random string, the user types this into the app>
WATCH_HOST=127.0.0.1
WATCH_PORT=8650
HERMES_API_KEY=<same as API_SERVER_KEY>
HERMES_SESSION_ID=watch
MIRROR_SECRET=<same as the route secret>
WHISPER_MODEL=base
WHISPER_LANGUAGE=en
```

`python3 -c "import secrets; print(secrets.token_urlsafe(32))"` makes a good secret.

### 5. Make it reachable from the phone

Use HTTPS. Two easy ways.

1. **A reverse proxy with a domain.** Caddy fetches the certificate by itself. If you have no domain, a name like `1-2-3-4.sslip.io` for your server's IP works.

   ```
   hermes.example.com {
       reverse_proxy /watch/* 127.0.0.1:8650
       reverse_proxy /health 127.0.0.1:8650
   }
   ```

   The URL for the app is then `https://hermes.example.com/watch/voice`.

2. **Tailscale.** Put the server and the phone on the same tailnet and set `WATCH_HOST` to the server's tailnet address. The URL is then `http://100.x.y.z:8650/watch/voice`. That traffic is private, so plain HTTP is fine there.

Never expose port 8650 to the open internet without HTTPS, because the token would travel in the clear. Treat the token like a password. If your agent can run commands on the server, anyone with the token can give it orders by voice.

### 6. Test without the watch

Any short Ogg or Opus voice clip will do.

```
python3 - <<'EOF'
import base64, json, urllib.request
ev = {"type": "watch_voice", "audio_seconds": 3, "max_wait_seconds": 28,
      "audio_ogg_base64": base64.b64encode(open("clip.ogg", "rb").read()).decode()}
req = urllib.request.Request("http://127.0.0.1:8650/watch/voice", json.dumps(ev).encode(),
      {"Content-Type": "application/json", "Authorization": "Bearer <WATCH_TOKEN>"})
print(urllib.request.urlopen(req, timeout=60).read().decode())
EOF
```

You should get a reply and a transcript back, and the exchange should appear in WhatsApp.

## Testing the app without any agent

`hermes_stub.py` answers every recording with a line saying how many seconds it heard. Run it on your PC, forward the port to the phone with `adb reverse tcp:8765 tcp:8765` and set the app's URL to `http://127.0.0.1:8765/watch`.
