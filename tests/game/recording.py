"""Check recorded PNGs, optional videos and tool return boundaries using the production MCP."""
import json
import os
import re
import subprocess
import time
from PIL import Image

from pause_binding import observer_input


def exercise_recording(work, play, rpc, block, log):
    def send(*lines, ticks, screenshot=False, **options):
        return play(dict(block(*lines), include_screenshot=screenshot, **options),
                    ticks, "recording-stopped", timeout=120)

    def rejected(*lines, ticks):
        result = rpc("tools/call", {"name": "input_script", "arguments": dict(block(*lines), include_screenshot=False)})
        assert result.get("isError"), result["content"][0]
        status = json.loads(result["content"][0]["text"])
        assert status["world"] == "paused" and status["ticks"] == ticks, status
        return status

    def size(name):
        with Image.open(work / name) as image:
            image.load()
            assert image.format == "PNG" and 0 < max(image.size) <= 2048, image.size
            return image.size

    result = send("CLEAR", 'LET $name = "run-" + Str(3)', 'BeginRecord($name + ".png")',
                  "Wait(12)", "EndRecord", 'ScreenShot($name + "-end.png")', ticks=12, screenshot=True)
    assert result["pause_reason"] == "end" and not result.get("capture_error"), result
    assert (work / "run-3-end.png").read_bytes() == (work / "recording-stopped.png").read_bytes()
    four = size("run-3.png")
    received = send('BeginRecord("single.png")', "EndRecord", ticks=0)
    assert received["pause_reason"] == "end" and size("single.png") != four
    result = send('BeginRecord("capped.png", 2)', "Wait(6)", "EndRecord", ticks=3, max_ticks=3)
    assert result["pause_reason"] == "max_ticks" and size("capped.png")
    result = send('BeginRecord("survivor.png", 5)', "Wait(12)", "EndRecord", ticks=12)
    assert result["pause_reason"] == "end" and size("survivor.png") == four
    result = send('BeginRecord("end-at-limit.png")', "Wait(1)", "EndRecord", "RETURN 3", ticks=1, max_ticks=1)
    assert result["pause_reason"] == "end" and result["return_value"] == 3 and size("end-at-limit.png"), result
    result = rejected('BeginRecord("duplicate-first.png")', 'BeginRecord("duplicate-second.png")', ticks=0)
    assert result["pause_reason"] == "error" and result["script_error"]["line"] == 3, result
    assert size("duplicate-first.png") and not (work / "duplicate-second.png").exists()
    send('BeginRecord("after-error.png") PAUSE', ticks=0)
    assert size("after-error.png")
    result = send("CLEAR", 'BeginRecord("observed-screen.png")', "ON(ScreenOpened)", "BEGIN",
                  "PAUSE", "END", "Key(e)", "Wait(10)", ticks=None)
    assert result["pause_reason"] == "pause" and result["events"][0]["event"] == "ScreenOpened", result
    assert size("observed-screen.png")
    send("CLEAR", "Key(escape)", "Wait(2)", ticks=3)
    result = send('BeginRecord("event-and-hotkey.png")', "ON(ScreenOpened)", "BEGIN", "EndRecord PAUSE", "END",
                  "Key(e) Key(f8)", "Wait(2)", ticks=1)
    assert result["pause_reason"] == "pause" and result["pause_listeners"][0]["event"] == "ScreenOpened", result
    assert size("event-and-hotkey.png")
    send("CLEAR", "Key(escape)", "Wait(2)", ticks=3)
    send("CLEAR", 'BeginRecord("long.png", 1)', "Wait(39)", ticks=39)
    assert size("long.png")[0] * size("long.png")[1] > four[0] * four[1]
    result = rejected('BeginRecord("missing-directory/failed.png")', "Key(f8)", "EndRecord",
                      'Print("after failure")', ticks=1)
    assert "capture_error" in result and "stdout" not in result, result
    assert send("CLEAR", "Wait(1)", ticks=1)["pause_reason"] == "end"
    result = rejected("CLEAR", 'BeginRecord("survived-shot-error.png")', "Wait(1)",
                      'ScreenShot("missing-directory/failed-shot.png")', "Wait(2)", ticks=1)
    assert "capture_error" in result and size("survived-shot-error.png"), result
    send("CLEAR", "PAUSE", 'BeginRecord("manual.png", 2)', "Wait(4)", "EndRecord", ticks=0)
    observer_input(work, "press f8")
    observer_input(work, "release f8")
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        reply = rpc("tools/call", {"name": "inspect_input", "arguments": {}})
        if reply["structuredContent"].get("pause_reason") == "end" and (work / "manual.png").is_file():
            break
        time.sleep(.05)
    else:
        raise AssertionError("manual recording never saved and reached END")
    assert size("manual.png")
    send("CLEAR", ticks=0)
    print("PASS: tick recording, file-only capture, capped playback, nested start and string paths.")

    mode = os.getenv("MINECRAFT_AGENT_TEST_VIDEO")
    if not mode:
        return
    send("IF (false)", "BEGIN", 'BeginRecord("skipped.mp4", 0)', "END", ticks=0)
    assert not (work / "skipped.mp4").exists()
    if mode == "missing":
        send("PAUSE", "Wait(20)", ticks=0)
        bad = rejected("Key(w)", 'BeginRecord("bad.mp4", 0)', 'Print("wrong")', ticks=1)
        assert bad["pause_reason"] == "error" and bad["script_error"]["line"] == 3, bad
        assert "FFmpeg" in bad["script_error"]["message"] and "stdout" not in bad, bad
        state = rpc("tools/call", {"name": "inspect_input", "arguments": {}})["structuredContent"]
        assert state["held"]["keys"].get("w") and state["queue"]["total"] == 1, state
        send("CLEAR", "Wait(1)", ticks=1)
        combined = rejected('ScreenShot("no-folder/test.png")', 'BeginRecord("bad.mp4", 0)',
                            'Print("wrong")', ticks=0)
        assert combined["script_error"]["line"] == 3 and "capture_error" in combined, combined
        print("PASS: FFmpeg checked at execution only, old input preserved.")
        return
    offset = len(log.read_text())
    marker = work / "measure-world"
    marker.touch()
    try:
        result = send('ScreenShot("first.png")', 'BeginRecord("walk.mp4", 0)', "KeyPress(w)", "Wait(20)", "KeyRelease(w)",
                      ticks=22, screenshot=True)
    finally:
        marker.unlink()
    assert result["pause_reason"] == "end"
    native = log.read_text()[offset:]
    measured = re.findall(r"AGENT_WORLD (true|false) (\d+)", native)
    running = [i for i, (paused, _) in enumerate(measured) if paused == "false"]
    assert len(running) > 5 and running[-1]-running[0]+1 == len(running), measured
    assert re.findall(r"AGENT_KEY 26 ([01])", native) == ["1", "0"], native
    check_video(work / "walk.mp4", work / "recording-stopped.png", 0.6)
    check_video(work / "walk.mp4", work / "first.png", first=True)
    send('LET $i = 0', 'BeginRecord("one.mp4", $i)', 'EndRecord', 'Print("saved")', ticks=0)
    check_video(work / "one.mp4")
    send('BeginRecord("short.mp4", 0)', "Wait(9)", "EndRecord", max_ticks=2, ticks=2)
    check_video(work / "short.mp4")
    send('BeginRecord("resume.mp4", 0)', "Wait(10) PAUSE", ticks=10)
    check_video(work / "resume.mp4")
    bad = rejected('BeginRecord("duplicate.mp4", 0)', 'BeginRecord("wrong.png")', ticks=0)
    assert bad["script_error"]["line"] == 3 and not (work / "wrong.png").exists(), bad
    check_video(work / "duplicate.mp4")
    result = send('BeginRecord("hotkey.mp4", 0)', "Key(f8)", "Wait(1)", ticks=1)
    assert result["pause_reason"] == "hotkey", result
    check_video(work / "hotkey.mp4")
    (work / "directory.mp4").mkdir()
    failure = rpc("tools/call", {"name": "input_script", "arguments": block(
        "CLEAR", 'BeginRecord("directory.mp4", 0)', "Wait(2)", "EndRecord", 'Print("later")')})
    status = json.loads(failure["content"][0]["text"])
    assert failure.get("isError") and failure["content"][1]["type"] == "image", status
    assert status["pause_reason"] == "pause" and status["ticks"] == 2 and "capture_error" in status, status
    assert "stdout" not in status and (work / "directory.mp4").is_dir()
    assert not list(work.glob(".minecraft-agent-*.mp4"))
    send("CLEAR", ticks=0)
    # A failed flush must consume the deferred F8 and leave the next call free to run.
    hotkey = rejected('BeginRecord("directory.mp4", 0)', "Key(f8)", "EndRecord", ticks=1)
    assert hotkey["pause_reason"] == "hotkey", hotkey
    recovered = send("CLEAR", "Wait(1)", ticks=None)
    combined = rejected('ScreenShot("no-folder/bad.png")', 'BeginRecord("saved.mp4", 0)',
                        "Wait(3)", ticks=0)
    retained = rpc("tools/call", {"name": "inspect_input", "arguments": {}})["structuredContent"]
    shot = rpc("tools/call", {"name": "input_script", "arguments": block(
        "CLEAR", 'BeginRecord("saved2.mp4", 0)', "Wait(2)", 'ScreenShot("no-folder/end.png") PAUSE')})
    send("CLEAR", "PAUSE", "Wait(2)", 'BeginRecord("free.mp4", 0)', "Wait(1)", ticks=0)
    send("Wait(1)", ticks=1)
    observer_input(work, "press f8")
    observer_input(work, "release f8")
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline and not (work / "free.mp4").exists():
        time.sleep(.1)
    manual = (work / "free.mp4").exists()
    check_video(work / "saved.mp4")
    check_video(work / "saved2.mp4")
    assert (recovered["ticks"], combined["pause_reason"], retained["queue"]["total"],
            len(shot["content"]), manual) == (1, "pause", 1, 2, True), (
                recovered["ticks"], combined, retained["queue"], len(shot["content"]), manual)
    check_video(work / "free.mp4")
    assert rpc("tools/call", {"name": "inspect_input", "arguments": {}})["structuredContent"]["world"] == "unpaused"
    send("CLEAR", ticks=0)
    print("PASS: video with native input and continuous server ticks, pause, cap and mutual exclusion.")


def check_video(path, stop=None, minimum=0, first=False):
    meta = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams",
                                               "-of", "json", path]))
    stream, = meta["streams"]
    assert stream["codec_name"] == "h264" and stream["avg_frame_rate"] == "30/1", stream
    assert float(stream["duration"]) >= minimum and int(stream["nb_frames"]) > 0
    if stop:
        from PIL import ImageChops, ImageStat
        pixels = subprocess.check_output(["ffmpeg", "-v", "error", "-i", path, "-vf",
            f"select=eq(n\\,{0 if first else int(stream['nb_frames']) - 1})", "-frames:v", "1", "-pix_fmt", "rgb24",
            "-f", "rawvideo", "pipe:1"])
        last = Image.frombytes("RGB", (stream["width"], stream["height"]), pixels)
        with Image.open(stop) as image:
            diff = ImageChops.difference(last, image.convert("RGB").resize(last.size))
            assert max(ImageStat.Stat(diff).mean) < 12, path


def cancel_video(work, log, block, submit, receive, client, play):
    target = work / "cancelled.mp4"
    target.write_bytes(b"previous")
    offset = len(log.read_text())
    request = submit("tools/call", {"name": "input_script", "arguments": block(
        'BeginRecord("cancelled.mp4", 0)', "Key(w)", "Wait(500)")})
    deadline = time.monotonic() + 10
    while "AGENT_KEY 26 1" not in log.read_text()[offset:]:
        if time.monotonic() > deadline:
            raise TimeoutError("video did not start")
        time.sleep(.05)
    client.stdin.write(json.dumps({"jsonrpc": "2.0", "method": "notifications/cancelled",
                                   "params": {"requestId": request}}) + "\n")
    client.stdin.flush()
    assert receive(request)["isError"]
    play(block("Wait(1)"), 1, "after-video-cancel")
    assert target.read_bytes() == b"previous"
    play(block('BeginRecord("cancelled.mp4", 0)', "Wait(3)"), 3, "reused")
    check_video(target, work / "reused.png")
    assert not list(work.glob(".minecraft-agent-*.mp4"))
    print("PASS: cancellation preserved existing file and allowed immediate path reuse.")
