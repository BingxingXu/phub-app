"""Regenerate the 12-second Media Foundation clock fixture using only lavfi."""
import argparse
import json
import math
from pathlib import Path
import struct
import subprocess


def generate(output):
    output.parent.mkdir(exist_ok=True)
    subprocess.run([
        "ffmpeg", "-nostdin", "-v", "error", "-y",
        "-f", "lavfi", "-i", "color=black:s=160x96:r=10:d=12",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=16000:duration=12",
        "-vf", "drawbox=c=white:t=fill:enable='gte(t,4)*lt(t,8)'",
        "-af", "volume=0:enable='gte(t,4)*lt(t,8)'",
        "-c:v", "libx264", "-profile:v", "baseline", "-level:v", "1.3",
        "-threads:v", "1", "-pix_fmt", "yuv420p", "-g", "10", "-sc_threshold", "0",
        "-c:a", "aac", "-profile:a", "aac_low", "-b:a", "32k", "-ar", "16000", "-ac", "1",
        "-map_metadata", "-1", "-movflags", "+faststart", str(output)
    ], check=True)


def verify(path):
    streams = json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-of", "json", "-show_streams", str(path)
    ]))["streams"]
    if [(s["codec_name"], s["profile"], float(s["duration"])) for s in streams] != [
            ("h264", "Constrained Baseline", 12), ("aac", "LC", 12)]:
        raise ValueError("Expected a 12s baseline H.264/AAC-LC file")
    video, audio = streams
    if (video["width"], video["height"], audio["sample_rate"], audio["channels"]) != (160, 96, "16000", 1):
        raise ValueError("Unexpected frame geometry or PCM format")
    command = ["ffmpeg", "-nostdin", "-v", "error", "-i", str(path)]
    pixels = subprocess.check_output([*command, "-an", "-pix_fmt", "gray", "-f", "rawvideo", "-"])
    if pixels != b"\x00" * (40*160*96) + b"\xff" * (40*160*96) + b"\x00" * (40*160*96):
        raise ValueError("Unexpected pixels or frame count")
    print("120 frames: 40 black, 40 white, 40 black")
    pcm = subprocess.check_output([*command, "-vn", "-c:a", "pcm_s16le", "-f", "s16le", "-"])
    for start in (1000, 5500, 9500, 4800, 1500):
        samples = struct.unpack_from("<16000h", pcm, start * 32)
        rms = math.sqrt(sum(x*x for x in samples) / len(samples))
        print(f"PCM {start}ms: {len(samples)} samples, RMS {rms:.1f}")
        if (rms >= 100 if 4000 <= start < 8000 else rms <= 1000):
            raise ValueError(f"Unexpected audio level at {start}ms")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify", action="store_true", help="Check the existing file without modifying it")
    output = Path(__file__).resolve().parent / "fixtures/media_clock.mp4"
    if not parser.parse_args().verify:
        generate(output)
    verify(output)


if __name__ == "__main__":
    main()
