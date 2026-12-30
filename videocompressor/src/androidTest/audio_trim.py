"""Run from the repo root with one adb device, FFmpeg (libx264), and Python 3."""

import json
import math
import subprocess
import tempfile
from array import array
from pathlib import Path


PACKAGE = "com.primaverahq.videocompressor.test"
APK = "videocompressor/build/outputs/apk/androidTest/debug/videocompressor-debug-androidTest.apk"


def run(*args, data=None):
    return subprocess.check_output(args, input=data, timeout=120)


def fixture(path, rate, start, end):
    # The picture switches to white at the same instant as the 1200 Hz marker.
    frequency = (f"if(lt(t,{start/1000}),3100,if(gte(t,{end/1000}),7900,"
                 "if(between(t,1.2,1.3),1200,440)))")
    run("ffmpeg", "-v", "error", "-f", "lavfi", "-i",
        "color=s=640x360:d=3:r=25,drawbox=color=white:t=fill:enable='gte(t,1.2)'",
        "-f", "lavfi", "-i", f"aevalsrc='0.5*sin(2*PI*t*{frequency})':s={rate}:d=3",
        "-c:v", "libx264", "-c:a", "aac", "-b:a", "128k", path)


def compress(source, output, start, end, fast, expect_error=False):
    run("adb", "shell", "-T", "run-as", PACKAGE, "sh", "-c", "'cat > cache/tones.mp4'",
        data=source.read_bytes())
    report = run("adb", "shell", "am", "instrument", "-w",
                 "-e", "trimStart", str(start), "-e", "trimEnd", str(end),
                 "-e", "fastStart", str(fast).lower(),
                 "-e", "expectError", str(expect_error).lower(),
                 PACKAGE + "/androidx.test.runner.AndroidJUnitRunner").decode()
    assert "OK (1 test)" in report, report
    if not expect_error:
        output.write_bytes(run("adb", "exec-out", "run-as", PACKAGE, "cat", "cache/export.mp4"))


def packets(path):
    info = run("ffprobe", "-v", "error", "-ignore_editlist", "1", "-select_streams", "a",
               "-show_entries", "packet=pos,size", "-of", "json", path)
    raw = path.read_bytes()
    return [raw[int(p["pos"]):int(p["pos"]) + int(p["size"])]
            for p in json.loads(info)["packets"]]


def decode(path, raw=False):
    if raw:
        # ADTS has neither MP4 edits nor a shortened final sample duration.
        stream = run("ffmpeg", "-v", "error", "-ignore_editlist", "1", "-i", path,
                     "-map", "0:a", "-c", "copy", "-f", "adts", "-")
        pcm = run("ffmpeg", "-v", "error", "-f", "aac", "-i", "-", "-f", "f32le", "-", data=stream)
    else:
        pcm = run("ffmpeg", "-v", "error", "-i", path, "-map", "0:a", "-f", "f32le", "-")
    return array("f", pcm)


def amplitude(samples, rate, freq):
    # Goertzel amplitude of a single tone.
    coeff = 2 * math.cos(2 * math.pi * freq / rate)
    a = b = 0
    for sample in samples:
        a, b = sample + coeff * a - b, a
    return 2 * math.sqrt(a * a + b * b - coeff * a * b) / len(samples)


def check_clip(folder, rate, start, end, fast):
    source = folder / f"source-{rate}.mp4"
    output = folder / f"clip-{rate}.mp4"
    fixture(source, rate, start, end)
    compress(source, output, start, end, fast)
    encoded = packets(output)
    raw = decode(output, raw=True)
    assert len(raw) == len(encoded) * 1024
    window = rate * 4 // 1000
    for freq in (3100, 7900):
        offsets = range(0, len(raw) - window, window // 2)
        peak = max(amplitude(raw[i:i + window], rate, freq)
                   for i in [*offsets, len(raw) - window])
        assert peak < 0.06, (rate, freq, peak)
    assert not set(packets(source)) & set(encoded)

    pcm = decode(output)
    count = (end * rate + 999) // 1000 - (start * rate + 999) // 1000
    assert count <= len(pcm) < count + 1024, (rate, len(pcm), count)
    for offset in (0, count - window):
        assert amplitude(pcm[offset:offset + window], rate, 440) > 0.3, (rate, offset)
    video = run("ffmpeg", "-v", "error", "-i", output, "-vf", "scale=1:1,format=gray",
                "-fps_mode", "passthrough", "-f", "rawvideo", "-")
    frames = json.loads(run("ffprobe", "-v", "error", "-select_streams", "v",
                            "-show_entries", "frame=pts_time", "-of", "json", output))["frames"]
    white = next(i for i, pixel in enumerate(video) if pixel > 200)
    change = float(frames[white]["pts_time"])
    assert abs(change - (1200 - start) / 1000) < 0.00005, change
    marker = round(change * rate)
    assert amplitude(pcm[marker - window:marker], rate, 440) > 0.35
    assert amplitude(pcm[marker:marker + window], rate, 1200) > 0.35
    info = json.loads(run("ffprobe", "-v", "error", "-show_streams", "-show_format",
                          "-of", "json", output))
    assert abs(float(info["format"]["duration"]) - (end - start) / 1000) < 0.00005
    for track in info["streams"]:
        assert abs(float(track["duration"]) - count / rate) < 0.00005, track
        assert abs(float(track["start_time"])) < 0.00005, track
    data = output.read_bytes()
    assert (data.index(b"moov") < data.index(b"mdat")) == fast
    print(f"{rate} Hz: checked {len(encoded)} AAC packets and {len(raw)} decoded samples")

    if fast:
        compress(source, output, -1, -1, True)
        original = packets(source)
        copied = packets(output)
        assert copied == original[-len(copied):] and len(copied) >= len(original) - 1

        # A sub-packet clip starting at zero needs the negative-PTS decoder preroll.
        compress(source, output, 0, 8, True)
        assert amplitude(decode(output)[:window], rate, 3100) > 0.3

        surround = folder / "surround.mp4"
        run("ffmpeg", "-v", "error", "-i", source, "-c:v", "copy", "-ac", "6",
            "-c:a", "aac", surround)
        compress(surround, output, start, end, True, expect_error=True)


def check_late_audio(folder):
    source = folder / "delayed.mp4"
    output = folder / "delayed-clip.mp4"
    run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=640x360:d=3:r=25",
        "-itsoffset", "1", "-f", "lavfi", "-i", "sine=440:r=44100:d=1.5",
        "-c:v", "libx264", "-c:a", "aac", source)
    compress(source, output, 600, 2360, False)
    pcm = decode(output)
    onset = next(i for i, sample in enumerate(pcm) if abs(sample) > 0.05)
    assert abs(onset / 44100 - 0.4) < 0.001, onset
    duration = run("ffprobe", "-v", "error", "-show_entries", "format=duration",
                   "-of", "csv=p=0", output)
    assert abs(float(duration) - 1.76) < 0.00005, duration


if __name__ == "__main__":
    subprocess.run(["bash", "gradlew", "-q", ":videocompressor:assembleDebugAndroidTest"], check=True)
    run("adb", "install", "-r", "-t", APK)
    with tempfile.TemporaryDirectory() as directory:
        check_clip(Path(directory), 48000, 600, 2360, True)
        check_clip(Path(directory), 44100, 603, 2360, False)
        check_late_audio(Path(directory))
