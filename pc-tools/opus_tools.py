"""Decode the watch's Opus frames to a 16 kHz WAV and show a loudness timeline."""
import math
import struct
import sys
import wave

import av


def read_frames(path):
    """Read a .opusframes file (each frame prefixed with a 2-byte little-endian length)."""
    data = open(path, "rb").read()
    frames, i = [], 0
    while i + 2 <= len(data):
        n = struct.unpack_from("<H", data, i)[0]
        frames.append(data[i + 2:i + 2 + n])
        i += 2 + n
    return frames


def decode_to_pcm(frames, rate=16000):
    ctx = av.CodecContext.create("libopus", "r")
    ctx.sample_rate = rate
    ctx.layout = "mono"
    resampler = av.AudioResampler(format="s16", layout="mono", rate=rate)
    pcm = bytearray()
    for f in frames:
        for frame in ctx.decode(av.Packet(f)):
            for out in resampler.resample(frame):
                pcm += bytes(out.planes[0])[: out.samples * 2]
    return bytes(pcm)


def save_wav(pcm, path, rate=16000):
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(pcm)


def loudness_timeline(pcm, rate=16000, step=0.1):
    n = int(rate * step)
    out = []
    for i in range(0, len(pcm) // 2, n):
        chunk = struct.unpack_from(f"<{min(n, len(pcm) // 2 - i)}h", pcm, i * 2)
        rms = math.sqrt(sum(s * s for s in chunk) / max(1, len(chunk)))
        out.append(rms)
    return out


if __name__ == "__main__":
    src = sys.argv[1]
    frames = read_frames(src)
    pcm = decode_to_pcm(frames)
    wav = src.rsplit(".", 1)[0] + ".wav"
    save_wav(pcm, wav)
    tl = loudness_timeline(pcm)
    print(f"{len(frames)} frames -> {len(pcm) / 32000:.2f} s of audio -> {wav}")
    print("loudness per 0.1 s (#### = loud):")
    print(" ".join("#" * min(8, int(r / 400)) or "." for r in tl))
