"""Verify asynchronous calls and completion listeners through the production MCP."""
import json
import re
from textwrap import dedent

from pause import assert_stopped_input


def exercise_async_calls(work, log, play, rpc, block, inspect):
    def run(name, source, ticks, reason="end", image=False):
        result = play({"script": dedent(source).strip(), "include_screenshot": image}, ticks, name)
        assert result["pause_reason"] == reason, result
        return result

    def send(*lines, ticks):
        result = play(dict(block(*lines), include_screenshot=False), ticks, "async-status")
        assert result["pause_reason"] == "end", result
        return result

    def query(**arguments):
        reply = rpc("tools/call", {"name": "inspect_input", "arguments": arguments})
        assert not reply.get("isError"), reply
        return reply["structuredContent"]

    send("CLEAR", "Wait(1)", ticks=1)
    offset = len(log.read_text())
    result = run("async-keys", """
        FUNCTION $step($key)
        BEGIN
            Key($key)
            RETURN 1
        END
        BEGIN
            Key(k)
            LET $job = AsyncCall($step, "w")
            ON(Resolved($job, $done))
            BEGIN
                Print("{}={}", $done.event, $done.value)
            END
            ON(Resolved($job))
            BEGIN
                Print("also")
            END
            KeyRelease(w) Key(space)
        END
    """, 2)
    # The observer maps vanilla's left binding to K and samples W, Space and K.
    samples = re.findall(r"AGENT_SAMPLE ([01]{3})", log.read_text()[offset:])
    assert samples == ["001", "110"], samples
    assert result["stdout"] == "Resolved=1\nalso\n" and "return_value" not in result, result
    event, = result["events"]
    assert event["event"] == "Resolved" and event["value"] == 1, event
    assert [(origin["line"], origin["resolved_id"]) for origin in event["listeners"]] == [
        (9, event["id"]), (13, event["id"])
    ], event

    result = run("async-late-registration", """
        FUNCTION $delayed($value)
        BEGIN
            Wait(1)
            RETURN $value
        END
        FUNCTION $launch()
        BEGIN
            LET $id = AsyncCall($delayed, {count: 36893488147419103233})
            ON(Resolved($id))
            BEGIN
                Print("expired")
            END
            RETURN $id
        END
        BEGIN
            LET $jobs = [null, null]
            SET $jobs[0] = $launch()
            SET $jobs[1] = AsyncCall($delayed, null)
            Wait(1)
            ON(Resolved($jobs[0], $done))
            BEGIN
                Print("first={}", $done.value.count)
            END
            Print("parent")
            ON(Resolved($jobs[0]))
            BEGIN
                Print("again")
            END
            ON(Resolved($jobs[1], $done))
            BEGIN
                Print("second={}", $done.value)
            END
            RETURN $jobs
        END
    """, 1)
    assert result["stdout"] == "first=36893488147419103233\nparent\nagain\nsecond=null\n", result
    first, second = result["return_value"]
    assert isinstance(first, str) and isinstance(second, str) and first != second, result
    assert [(event["id"], event["value"]) for event in result["events"]] == [
        (first, {"count": 36893488147419103233}), (first, {"count": 36893488147419103233}), (second, None)
    ], result
    assert all(len(event["listeners"]) == 1 for event in result["events"]), result

    run("async-before-resume", """
        FUNCTION $delayed($ticks, $value)
        BEGIN
            Wait($ticks)
            RETURN $value
        END
        BEGIN
            LET $short = AsyncCall($delayed, 2, "short")
            LET $long = AsyncCall($delayed, 4, "long")
            ON(Resolved($short, $done))
            BEGIN
                Print("ready={}", $done.value)
            END
            ON(Resolved($long, $done))
            BEGIN
                Print("ready={}", $done.value)
                ScreenShot("async-saved.png") PAUSE
                Print("resumed")
            END
            Wait(1) PAUSE
            Wait(2)
            ON(Resolved($short, $done))
            BEGIN
                Print("late={}", $done.value)
            END
            Wait(3)
        END
    """, 1, "pause")
    state = query(queue="inline", limit=100)
    assert [row["state"] for row in state["listeners"]] == ["ready", "ready"], state
    short, long = (row["resolved_id"] for row in state["listeners"])
    assert short != long
    assert {call["async_id"] for call in state["active_calls"]} == {short, long}, state
    page = query(queue="inline", limit=2)
    rows = list(page["queue"]["entries"])
    while cursor := page["queue"]["next_cursor"]:
        page = query(queue="inline", cursor=cursor, limit=2)
        rows.extend(page["queue"]["entries"])
    assert {row["async_id"]: row["remaining_ticks"] for row in rows
            if "async_id" in row and "remaining_ticks" in row} == {short: "1", long: "3"}, rows
    query(queue="file", path="async-queue.json")
    exported = json.loads((work / "async-queue.json").read_text())
    assert exported["queue"]["entries"] == rows and exported["listeners"] == state["listeners"], exported

    # Another submission cannot subscribe even though the active ID is visible in inspection.
    invalid = dict(block(f"ON(Resolved({json.dumps(long)}))", "BEGIN", "PAUSE", "END", "Wait(1)"),
                   include_screenshot=False)
    rejected = rpc("tools/call", {"name": "input_script", "arguments": invalid})
    assert rejected.get("isError"), rejected
    diagnostic = json.loads(rejected["content"][0]["text"])
    assert diagnostic["pause_reason"] == "error" and diagnostic["ticks"] == 0, diagnostic
    failure = diagnostic["script_error"]
    assert failure["line"] == 2 and "id" in failure["message"].lower(), failure
    surviving = query(queue="inline", limit=100)
    assert all(surviving[key] == state[key] for key in ("queue", "active_calls", "listeners")), surviving

    stopped = run("async-returned", """
        BEGIN
            Wait(5)
        END
    """, 3, "pause", image=True)
    assert stopped["stdout"] == "ready=short\nlate=short\nready=long\n", stopped
    assert [event["id"] for event in stopped["events"]] == [short, short, long], stopped
    origin, = stopped["pause_listeners"]
    assert origin["event"] == "Resolved" and origin["resolved_id"] == long, stopped
    assert (work / "async-saved.png").read_bytes() == (work / "async-returned.png").read_bytes()
    state = inspect()
    assert state["listeners"] == [dict(origin, state="handling")] and not state.get("active_calls"), state
    assert_stopped_input(work, log, inspect, state)
    send("CLEAR_LISTENERS", ticks=0)
    unregistered = inspect()
    assert not unregistered["listeners"] and unregistered["queue"] == state["queue"], unregistered
    resumed = send("Wait(2)", ticks=2)
    assert resumed["stdout"] == "resumed\n" and not resumed.get("events"), resumed
    state = inspect()
    assert state["queue"]["total"] == 0 and not state["listeners"], state

    result = run("async-clear-entry", """
        FUNCTION $clear_entry()
        BEGIN
            Wait(1)
            CLEAR
            Wait(2)
            Print("survived")
            RETURN "child"
        END
        BEGIN
            LET $job = AsyncCall($clear_entry)
            ON(Resolved($job))
            BEGIN
                Print("discarded")
            END
            Wait(10)
            RETURN "parent"
        END
    """, 3)
    assert result["stdout"] == "survived\n" and not result.get("events") and "return_value" not in result, result
    state = inspect()
    assert state["queue"]["total"] == 0 and not state.get("active_calls") and not state["listeners"], state
    print("PASS: asynchronous key overlap, late registration, call IDs, stopped frame and retained work.")
