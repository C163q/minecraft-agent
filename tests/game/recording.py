"""Check recorded PNGs and tool return boundaries using the production MCP."""
import json
import time
from PIL import Image

from pause_binding import observer_input


def exercise_recording(work, play, rpc, block):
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
