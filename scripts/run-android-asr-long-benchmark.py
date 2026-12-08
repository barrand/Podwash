#!/usr/bin/env python3
"""Run the Phase 1 long-episode Vosk benchmark on a connected Android phone.

  prepare  Push compressed source audio and build the pinned 16 kHz WAV on the phone.
  run      Cold-start the benchmark service with the screen off and collect results.

Keep source audio and pulled transcripts outside the repository.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time


ROOT = Path(__file__).resolve().parents[1]
APP_ID = "com.barrandfarm.podwash"
ACTIVITY = f"{APP_ID}/.AsrBenchmarkActivity"
BENCH = "files/bench"
WORD_SOURCE = ROOT / "PodWash/PodWash/WordCategories.swift"
# The PRD default profile (WordCategories.defaultEnabledIDs).
DEFAULT_CATEGORIES = ("fWord", "sWord", "dWord", "racialSlur")


def sh(adb, *args, check=True, capture=True, stdin=None):
    result = subprocess.run([adb, *args], check=check, stdin=stdin,
                            capture_output=capture, text=stdin is None)
    return result.stdout if capture else None


def run_as(adb, command, check=True):
    return sh(adb, "shell", f"run-as {APP_ID} sh -c '{command}'", check=check)


def push_private(adb, local, remote):
    with open(local, "rb") as stream:
        subprocess.run([adb, "exec-in", f"run-as {APP_ID} sh -c 'cat > {remote}'"],
                       stdin=stream, check=True)


def sha256(path):
    with open(path, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def device_sha256(adb, remote):
    out = run_as(adb, f"sha256sum {remote}", check=False).strip()
    return out.split()[0] if out else None


def default_words():
    text = WORD_SOURCE.read_text(encoding="utf-8")
    words = set()
    for name in DEFAULT_CATEGORIES:
        block = re.search(rf"static let {name}Seeds: \[String\] = \[(.*?)\]", text, re.S)
        if not block:
            raise SystemExit(f"Could not find {name}Seeds in {WORD_SOURCE}")
        words.update(re.findall(r'"([^"]+)"', block.group(1)))
    return sorted(words)


def wait_for(adb, remote, timeout_s, poll_s):
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        out = run_as(adb, f"cat {remote} 2>/dev/null", check=False)
        if out.strip():
            return json.loads(out)
        time.sleep(poll_s)
    raise SystemExit(f"Timed out waiting for {remote}")


def prepare(args):
    sources = [Path(p) for p in args.sources]
    run_as(args.adb, f"mkdir -p {BENCH}/source")
    record = {"sources": []}
    for source in sources:
        digest = sha256(source)
        remote = f"{BENCH}/source/{source.name}"
        if device_sha256(args.adb, remote) != digest:
            push_private(args.adb, source, remote)
        if device_sha256(args.adb, remote) != digest:
            raise SystemExit(f"Checksum mismatch after pushing {source.name}")
        record["sources"].append({"name": source.name, "bytes": source.stat().st_size, "sha256": digest})
    run_as(args.adb, f"rm -f {BENCH}/prepare.json {BENCH}/fixture.wav")
    sh(args.adb, "shell", "am", "start", "-n", ACTIVITY,
       "--es", "prepare_sources", ",".join(s.name for s in sources),
       "--ei", "max_seconds", str(args.max_seconds))
    report = wait_for(args.adb, f"{BENCH}/prepare.json", 1800, 5)
    if report.get("status") != "complete":
        raise SystemExit(f"Preparation failed: {report}")
    report["fixture_sha256"] = device_sha256(args.adb, f"{BENCH}/fixture.wav")
    report["fixture_bytes"] = int(run_as(args.adb, f"stat -c %s {BENCH}/fixture.wav").strip())
    record.update(report)
    print(json.dumps(record, indent=2))
    if args.pull:
        with open(args.pull, "wb") as stream:
            subprocess.run([args.adb, "exec-out", f"run-as {APP_ID} cat {BENCH}/fixture.wav"],
                           stdout=stream, check=True)
        if sha256(args.pull) != report["fixture_sha256"]:
            raise SystemExit("Pulled fixture checksum mismatch")


def device_state(adb):
    power = sh(adb, "shell", "dumpsys power")
    battery = sh(adb, "shell", "dumpsys battery")
    thermal = sh(adb, "shell", "dumpsys thermalservice")
    def field(text, name):
        match = re.search(rf"{name}[=:]\s*(\S+)", text)
        return match.group(1) if match else None
    temps = re.findall(r"Temperature\{mValue=([-\d.]+), mType=(\d+), mName=(\w+), mStatus=(\d+)\}",
                       thermal.split("Current temperatures from HAL:")[-1].split("Current cooling")[0])
    return {
        "time": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "wakefulness": field(power, "mWakefulness"),
        "battery_level": int(field(battery, "level") or -1),
        "battery_temp_c": int(field(battery, "temperature") or 0) / 10,
        "usb_powered": field(battery, "USB powered"),
        "thermal_status": field(thermal, "Thermal Status"),
        "hal_temperatures": [{"name": n, "type": int(t), "value_c": float(v), "status": int(s)}
                             for v, t, n, s in temps],
    }


def screen_off(adb):
    sh(adb, "shell", "input keyevent KEYCODE_SLEEP")
    for _ in range(20):
        if device_state(adb)["wakefulness"] in ("Asleep", "Dozing"):
            return
        time.sleep(0.5)
    raise SystemExit("The screen did not turn off.")


def run(args):
    expected = args.fixture_sha256
    actual = device_sha256(args.adb, f"{BENCH}/fixture.wav")
    if actual != expected:
        raise SystemExit(f"Fixture checksum on the phone is {actual}, expected {expected}")
    words = default_words()
    tmp = Path(args.out).with_suffix(".words.txt")
    tmp.write_text("\n".join(words) + "\n", encoding="utf-8")
    push_private(args.adb, tmp, f"{BENCH}/words.txt")
    tmp.unlink()

    out = {
        "fixture_sha256": expected,
        "target_words": len(words),
        "device": {key: sh(args.adb, "shell", "getprop", prop).strip() for key, prop in {
            "model": "ro.product.model", "build": "ro.build.display.id",
            "android": "ro.build.version.release", "sdk": "ro.build.version.sdk",
            "soc": "ro.soc.model"}.items()},
        "runs": [],
    }
    for index in range(1, args.runs + 1):
        run_id = f"{args.prefix}-{index}"
        if index > 1:
            cool_down(args)
        sh(args.adb, "shell", "am", "force-stop", APP_ID)
        run_as(args.adb, f"rm -rf {BENCH}/runs/{run_id}")
        before = device_state(args.adb)
        sh(args.adb, "shell", "input keyevent KEYCODE_WAKEUP")
        sh(args.adb, "shell", "wm dismiss-keyguard", check=False)
        sh(args.adb, "shell", "am", "start", "-W", "-n", ACTIVITY, "--es", "run_id", run_id)
        time.sleep(5)  # Let the launch and keyguard dismissal settle before sleeping.
        screen_off(args.adb)
        time.sleep(10)
        if device_state(args.adb)["wakefulness"] == "Awake":
            raise SystemExit(f"{run_id}: the screen woke right after sleeping; not a screen-off run")
        print(f"{run_id}: started with the screen off", flush=True)
        during = []
        woke = 0
        deadline = time.monotonic() + args.timeout_min * 60
        result = None
        while time.monotonic() < deadline:
            time.sleep(30)
            during.append(device_state(args.adb))
            if during[-1]["wakefulness"] == "Awake":
                woke += 1
                print(f"{run_id}: screen woke at {during[-1]['time']}; turning it off", flush=True)
                screen_off(args.adb)
            text = run_as(args.adb, f"cat {BENCH}/runs/{run_id}/result.json 2>/dev/null", check=False)
            if text.strip():
                result = json.loads(text)
                break
        if result is None:
            raise SystemExit(f"{run_id} did not finish within {args.timeout_min} minutes")
        after = device_state(args.adb)
        if args.pull_dir:
            target = Path(args.pull_dir) / run_id
            target.mkdir(parents=True, exist_ok=True)
            for name in ("transcript.json", "intervals.json"):
                with open(target / name, "wb") as stream:
                    subprocess.run([args.adb, "exec-out", f"run-as {APP_ID} cat {BENCH}/runs/{run_id}/{name}"],
                                   stdout=stream, check=True)
        out["runs"].append({"run_id": run_id, "host_before": before, "host_after": after,
                            "host_wakefulness_samples": sorted({s["wakefulness"] for s in during}),
                            "host_screen_wakes": woke,
                            "screen_off_valid": woke == 0 and result.get("samples", {}).get("interactive_count") == 0,
                            "host_max_battery_temp_c": max([s["battery_temp_c"] for s in during] or [0]),
                            "device": result})
        status = result.get("status")
        print(f"{run_id}: {status}, {result.get('elapsed_ms', 0) / 60000:.2f} min, "
              f"VmHWM {result.get('vm_hwm_kb', 0) / 1024:.0f} MiB", flush=True)
        Path(args.out).write_text(json.dumps(out, indent=2) + "\n", encoding="utf-8")
        if status != "complete":
            raise SystemExit(result.get("error"))


def cool_down(args):
    """Wait until the battery is back near ambient before the next cold run."""
    deadline = time.monotonic() + args.cooldown_max_min * 60
    while time.monotonic() < deadline:
        state = device_state(args.adb)
        if state["battery_temp_c"] <= args.cooldown_c:
            return
        print(f"cooling: battery {state['battery_temp_c']} C", flush=True)
        time.sleep(30)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--adb", default="adb")
    sub = parser.add_subparsers(dest="command", required=True)
    p = sub.add_parser("prepare")
    p.add_argument("sources", nargs="+")
    p.add_argument("--max-seconds", type=int, default=3600)
    p.add_argument("--pull", help="Copy the prepared WAV back to this host path")
    p.set_defaults(func=prepare)
    r = sub.add_parser("run")
    r.add_argument("--fixture-sha256", required=True)
    r.add_argument("--out", required=True, help="Result JSON path")
    r.add_argument("--runs", type=int, default=3)
    r.add_argument("--prefix", default="vosk-cold")
    r.add_argument("--timeout-min", type=float, default=30)
    r.add_argument("--cooldown-c", type=float, default=32.0)
    r.add_argument("--cooldown-max-min", type=float, default=20)
    r.add_argument("--pull-dir", help="Copy transcripts and intervals here (outside the repository)")
    r.set_defaults(func=run)
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
