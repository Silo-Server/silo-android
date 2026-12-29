#!/usr/bin/env python3
"""Measure how smoothly an Android TV app moves, and compare builds or apps.

Sends one fixed set of remote-control presses to the app on screen and reads
Android's own frame timings (`dumpsys gfxinfo`). It works on any app with a
card-based home screen, so the same presses can time Silo, Plex or another TV client.

    # One build or app that is already installed and signed in
    scripts/tv-ui-benchmark.py run -s SERIAL --label main --out main.json
    scripts/tv-ui-benchmark.py run -s SERIAL --package com.plexapp.android --label plex --out plex.json

    # Builds of Silo taking turns on one device; the first is what the others are judged against
    scripts/tv-ui-benchmark.py compare -s SERIAL base.apk change.apk --runs 3 --out compare.json

    # Print saved results side by side
    scripts/tv-ui-benchmark.py report main.json plex.json

A run starts the app from cold, waits for its first screen, then makes the
same pass twice: "cold" (new process) and "warm" (everything just visited).
Each pass has two parts:

    rail   eight cards along the first row, and seven back
    rows   down four rows, and three back up

An app can drop a press while it is still moving. A fixed way back would then
overshoot into a menu and time that instead. So the last steps back are not
timed: the script takes them one by one until the first screen is back, and
stops with an error if it never is.

A run takes about a minute, or half that with only `--part rail`. One run is
enough to try an idea; use `--runs 5` for a number to publish. Compare only
results from the same device, library and display mode, and with the same
accessibility services running. Compose does extra work while an accessibility
service is active, and some TV launchers install one.

Processor time (`cpu` in the JSON) is the CPU time the app used for a pass,
on its main thread, its render thread and all others (picture decoding,
network, garbage collection). It needs no display, so it is the figure to
trust on an emulator, where most of a frame's time is spent waiting for the
host. What a viewer gets, "late" and the percentiles, only a real TV box can
show.

Frame time is from the frame's planned start to its completion, as `gfxinfo`
counts it. "late" is the share that took 17 ms or more, longer than one frame
at 60 Hz. It comes from the histogram, which counts whole milliseconds. "janky"
is Android's own figure, whose rule changed in Android 12.
"""

import argparse
import glob
import json
import os
import re
import shlex
import statistics
import subprocess
import sys
import time

SILO = "org.siloserver.silo"
UP, DOWN, LEFT, RIGHT = (f"KEYCODE_DPAD_{way}" for way in ("UP", "DOWN", "LEFT", "RIGHT"))

# name: (key out, presses, key back, seconds between presses)
PARTS = {
    "rail": (RIGHT, 8, LEFT, 0.3),
    "rows": (DOWN, 4, UP, 0.8),
}
PASSES = ("cold", "warm")
SHADERS_SAVED_SECONDS = 5
SETTLE_SECONDS = 1.0
PRELUDE_GAP_SECONDS = 1.5
ATTEMPTS = 4
FRAME_BUDGET_MS = 1000 / 60

# Where a frame's time goes: (stage, start column, end column) of `framestats`.
STAGES = (
    ("wait", "IntendedVsync", "HandleInputStart"),
    ("input", "HandleInputStart", "AnimationStart"),
    ("compose", "AnimationStart", "PerformTraversalsStart"),
    ("layout", "PerformTraversalsStart", "DrawStart"),
    ("record", "DrawStart", "SyncQueued"),
    ("queue", "SyncQueued", "SyncStart"),
    ("sync", "SyncStart", "IssueDrawCommandsStart"),
    ("draw", "IssueDrawCommandsStart", "SwapBuffers"),
    ("finish", "SwapBuffers", "FrameCompleted"),
)


class BenchmarkError(Exception):
    pass


class Device:
    def __init__(self, serial):
        self.command = [os.environ.get("ADB", "adb")] + (["-s", serial] if serial else [])

    def adb(self, *args, timeout=60, check=True):
        result = subprocess.run(
            [*self.command, *args], capture_output=True, text=True, timeout=timeout, stdin=subprocess.DEVNULL,
        )
        if check and result.returncode != 0:
            raise BenchmarkError(f"adb {' '.join(args)}: {(result.stderr or result.stdout).strip()}")
        return result.stdout.replace("\r", "")

    def shell(self, script, **kwargs):
        return self.adb("shell", script, **kwargs)

    def describe(self):
        def prop(name):
            return self.shell(f"getprop {name}").strip()

        # The first line is the time between two refreshes, in nanoseconds.
        period = self.shell("dumpsys SurfaceFlinger --latency").split()
        return {
            "model": prop("ro.product.model"),
            "android": prop("ro.build.version.release"),
            "sdk": int(prop("ro.build.version.sdk")),
            "size": self.shell("wm size").strip().splitlines()[-1].split(": ")[-1],
            "refresh_hz": round(1e9 / int(period[0]), 2) if period and int(period[0]) else None,
            "accessibility": self.shell("settings get secure enabled_accessibility_services").strip(),
            "animator_scale": self.shell("settings get global animator_duration_scale").strip(),
        }


# MARK: - Reading gfxinfo


def parse_summary(text):
    """The totals `gfxinfo` keeps since its last reset."""

    def number(pattern):
        match = re.search(pattern, text)
        return int(match.group(1)) if match else None

    histogram = re.search(r"^HISTOGRAM: (.*)$", text, re.M)
    buckets = re.findall(r"(\d+)ms=(\d+)", histogram.group(1)) if histogram else []
    return {
        "frames": number(r"Total frames rendered: (\d+)") or 0,
        "janky": number(r"Janky frames: (\d+)") or 0,
        "histogram": {int(ms): int(count) for ms, count in buckets if int(count)},
    }


def parse_framestats(text):
    """Milliseconds per stage for each of the last frames of every window."""
    frames = {}
    header = None
    for line in text.splitlines():
        cells = line.strip().rstrip(",").split(",")
        if "IntendedVsync" in cells:
            header = cells
        elif line.startswith("---PROFILEDATA---"):
            header = None if header else header
        elif header and len(cells) == len(header) and cells[0].isdigit():
            row = dict(zip(header, map(int, cells)))
            # Any flag marks a frame whose times don't add up, such as a window's first.
            if row["Flags"] != 0 or row["FrameCompleted"] < row["IntendedVsync"]:
                continue
            frames[row["IntendedVsync"]] = {
                stage: max(row[end] - row[start], 0) / 1e6 for stage, start, end in STAGES
            }
    return list(frames.values())


def percentile(histogram, share):
    total = sum(histogram.values())
    seen = 0
    for ms in sorted(histogram):
        seen += histogram[ms]
        if seen >= total * share:
            return ms
    return None


def over(histogram, limit_ms):
    total = sum(histogram.values())
    return sum(count for ms, count in histogram.items() if ms > limit_ms) / total if total else None


def merged(histograms):
    result = {}
    for histogram in histograms:
        for ms, count in histogram.items():
            result[int(ms)] = result.get(int(ms), 0) + count
    return result


# MARK: - Processor time


def cpu_times(device, package):
    """Milliseconds each kind of thread has used since the app started."""
    pid = device.shell(f"pidof -s {package}").strip()
    if not pid:
        raise BenchmarkError(f"{package} is not running")
    ticks = int(device.shell("getconf CLK_TCK").strip())
    totals = {"main": 0, "render": 0, "other": 0}
    whole = 0
    has_main = False
    for line in device.shell(f"cat /proc/{pid}/stat /proc/{pid}/task/*/stat", check=False).splitlines():
        match = re.match(r"(\d+) \((.*)\) (.*)", line)
        if not match:
            continue
        thread, name, fields = match.group(1), match.group(2), match.group(3).split()
        used = (int(fields[11]) + int(fields[12])) * 1000 / ticks
        if not whole:
            # The process's own line comes first and also counts threads that have ended.
            whole = used
        elif thread == pid:
            totals["main"] = used
            has_main = True
        elif name == "RenderThread":
            totals["render"] = used
    if not has_main:
        raise BenchmarkError(f"the processor time of {package} could not be read")
    totals["other"] = whole - totals["main"] - totals["render"]
    return totals


# MARK: - Running


def launch(device, package):
    device.shell(f"am force-stop {package}")
    device.shell("input keyevent 224")  # wake
    launcher = "-a android.intent.action.MAIN -c android.intent.category.LEANBACK_LAUNCHER"
    activities = device.shell(f"cmd package query-activities --brief {launcher}").split()
    activity = next((name for name in activities if name.startswith(f"{package}/")), None)
    if not activity:
        raise BenchmarkError(f"{package} has no TV launcher activity")
    output = device.shell(f"am start -W -n {activity}")
    if "Error" in output:
        raise BenchmarkError(f"{package} did not start: {output.strip()}")


def foreground(device):
    output = device.shell("dumpsys activity activities | grep -m1 -E 'mResumedActivity|topResumedActivity'", check=False)
    match = re.search(r"\s([\w.]+)/", output)
    return match.group(1) if match else None


def screen(device):
    """What the screen shows and where its highlight is, to recognise it later."""
    path = "/data/local/tmp/tv-ui-benchmark.xml"
    device.shell(f"uiautomator dump {path} > /dev/null 2>&1", check=False)
    layout = device.shell(f"cat {path}; rm -f {path}", check=False)
    if "<hierarchy" not in layout:
        raise BenchmarkError(
            "Android could not read the screen's layout. Close any other tool that reads or drives this device, "
            "such as Appium or a device panel: it would slow the app down as well",
        )
    highlight, words = None, set()
    for node in re.findall(r"<node [^>]*>", layout):
        field = dict(re.findall(r'([\w-]+)="([^"]*)"', node))
        if field["focused"] == "true":
            highlight = field["bounds"]
        words.update((field[name], field["bounds"]) for name in ("text", "content-desc") if field[name])
    if not highlight:
        raise BenchmarkError("nothing on screen is highlighted; is the app signed in and on its home screen?")
    return highlight, words


def likeness(a, b):
    """How much of two screens is the same words in the same places; 0 when the highlight is elsewhere."""
    return len(a[1] & b[1]) / max(len(a[1] | b[1]), 1) if a[0] == b[0] else 0


# Below 1, for a line that loaded late. A row one card along shares little more than the menu.
SAME_SCREEN = 0.8


def settled_screen(device):
    """The first screen once it has stopped changing."""
    last = screen(device)
    for _ in range(8):
        now = screen(device)
        if likeness(last, now) > 0.95:
            return now
        last = now
    raise BenchmarkError("the first screen never stopped changing")


def return_to(device, start, key):
    """Steps back until [start] is on screen again; returns how many steps that took."""
    seen = []
    for steps in range(6):
        now = screen(device)
        if likeness(now, start) >= SAME_SCREEN:
            # Reading the layout wakes accessibility code in the app. Let it go quiet again.
            time.sleep(SETTLE_SECONDS)
            return steps
        seen.append(f"{likeness(now, start):.0%} at {now[0]} {sorted(word for word, _ in now[1] - start[1])[:4]}")
        device.shell(f"input keyevent {key}")
        time.sleep(SETTLE_SECONDS)
    raise BenchmarkError(f"{key} never brought the first screen back. Seen, and how alike it was:\n  " + "\n  ".join(seen))


def press(device, package, keys, gap):
    """
    Plays the presses from one process on the device, so they keep their pace.
    Before Android 12 every `input keyevent` starts a new Java process, which
    takes most of a second and slows down the app being timed.
    """
    path = "/data/local/tmp/tv-ui-benchmark.keys"
    steps = "\n".join(f"DispatchPress({key})\nUserWait({round(gap * 1000)})" for key in keys)
    output = device.shell(
        f"printf '%s\\n' {shlex.quote(f'start data >>{chr(10)}{steps}')} > {path}; "
        f"monkey -p {package} -c android.intent.category.LEANBACK_LAUNCHER -f {path} 1; rm -f {path}",
    )
    # It reports how many it injected even when it stops early, as it does after a crash.
    if "Events injected" not in output or "aborted" in output:
        raise BenchmarkError(f"the presses could not be sent: {output.strip()}")


def one_run(device, package, first_screen_seconds, prelude, chosen, passes=PASSES):
    launch(device, package)
    time.sleep(first_screen_seconds)
    if prelude:
        # A menu needs a moment to open before it takes the next key, and the page it opens loads like the first one did.
        press(device, package, prelude, PRELUDE_GAP_SECONDS)
        time.sleep(first_screen_seconds)
    parts = {}
    start = settled_screen(device)
    time.sleep(SETTLE_SECONDS)
    for name in passes:
        for part in chosen:
            out, presses, back, gap = PARTS[part]
            device.shell(f"dumpsys gfxinfo {package} reset > /dev/null")
            before = cpu_times(device, package)
            started = time.monotonic()
            press(device, package, [out] * presses + [back] * (presses - 1), gap)
            pressed = time.monotonic() - started
            time.sleep(SETTLE_SECONDS)
            after = cpu_times(device, package)
            text = device.shell(f"dumpsys gfxinfo {package} framestats")
            result = parse_summary(text)
            result["stages"] = parse_framestats(text)
            result["seconds"] = round(pressed, 2)
            result["cpu"] = {kind: after[kind] - before[kind] for kind in before}
            # One step is left when every press landed.
            result["steps_left"] = return_to(device, start, back)
            parts[f"{name}/{part}"] = result
    if foreground(device) != package:
        raise BenchmarkError(f"{package} was no longer on screen at the end of the run")
    still = [name for name, part in parts.items() if not part["frames"]]
    if still:
        raise BenchmarkError(f"{package} drew no frames in {', '.join(still)}; is it signed in and on its home screen?")
    return parts


def checked_run(device, args, passes=PASSES):
    """A run, made again if it went astray, so one slip doesn't cost a long comparison."""
    for attempt in range(ATTEMPTS):
        try:
            return one_run(device, args.package, args.first_screen, args.prelude, args.part or list(PARTS), passes)
        except BenchmarkError as error:
            if attempt == ATTEMPTS - 1:
                raise
            print(f"Trying again: {error}", file=sys.stderr)


def installed_build(device, package):
    dump = device.shell(f"dumpsys package {package}")
    version = re.search(r"versionName=(\S+)", dump)
    if not version:
        raise BenchmarkError(f"{package} is not installed")
    compiled = re.search(r"\[status=([\w-]+)\]", dump)
    return {"package": package, "version": version.group(1), "compiled": compiled.group(1) if compiled else None}


def compile_with_profile(device, package):
    """Compile as a device does once it has been idle, so a new install isn't timed while interpreted."""
    answer = device.shell(
        f"am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE "
        f"{package}/androidx.profileinstaller.ProfileInstallReceiver",
    )
    # 1 is saved, 2 is saved before. Without a profile the next command says "Success" and compiles nothing.
    if not re.search(r"result=[12]\b", answer):
        raise BenchmarkError(f"{package} has no baseline profile to compile, or could not save it: {answer.strip()}")
    output = device.shell(f"cmd package compile -f -m speed-profile {package}", timeout=300)
    if "Success" not in output:
        raise BenchmarkError(f"compiling {package}: {output.strip()}")


def check_package(apk, package):
    """Stops before an APK of another app is installed, where the Android SDK is there to ask."""
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    tools = sorted(glob.glob(f"{sdk}/build-tools/*/aapt2")) if sdk else []
    if not tools:
        return
    result = subprocess.run([tools[-1], "dump", "packagename", apk], capture_output=True, text=True, stdin=subprocess.DEVNULL)
    found = result.stdout.strip()
    if result.returncode != 0 or found != package:
        raise BenchmarkError(f"{apk} is {found or 'no APK'}, not {package}; name the app to time with --package")


def updated_at(device, package):
    match = re.search(r"lastUpdateTime=(.+)", device.shell(f"dumpsys package {package}"))
    return match.group(1).strip() if match else None


def install(device, apk, package):
    before = updated_at(device, package)
    device.adb("install", "-r", "-d", "-t", apk, timeout=300)
    if updated_at(device, package) == before:
        raise BenchmarkError(f"{apk} was installed as another app than {package}; name the app to time with --package")
    # The profile installer answers only once the app has run after an install.
    launch(device, package)
    time.sleep(3)
    compile_with_profile(device, package)


# MARK: - Reporting


def rows_of(result):
    """One line of figures per pass and part, plus every part of a pass together."""
    runs = result["runs"]
    parts = [part for part in PARTS if f"warm/{part}" in runs[0]]
    for name in PASSES:
        for part in (*parts, "all"):
            keys = [f"{name}/{p}" for p in (parts if part == "all" else (part,))]
            per_run = [merged(run[key]["histogram"] for key in keys) for run in runs]
            pooled = merged(per_run)
            if not pooled:
                continue
            frames = sum(run[key]["frames"] for run in runs for key in keys)
            lates = [over(histogram, FRAME_BUDGET_MS) for histogram in per_run if histogram]
            stages = [stage for run in runs for key in keys for stage in run[key]["stages"]]
            yield f"{name}/{part}", {
                "frames": round(frames / len(runs)),
                "janky": sum(run[key]["janky"] for run in runs for key in keys) / max(frames, 1),
                "late": over(pooled, FRAME_BUDGET_MS),
                "late_range": (min(lates), max(lates)),
                "p50": percentile(pooled, 0.50),
                "p95": percentile(pooled, 0.95),
                "p99": percentile(pooled, 0.99),
                "cpu": [
                    {kind: sum(run[key]["cpu"][kind] for key in keys) for kind in ("main", "render", "other")}
                    for run in runs
                ],
                "stages": {
                    stage: statistics.fmean(frame[stage] for frame in stages) for stage, _, _ in STAGES
                } if stages else {},
            }


def print_report(results):
    settings = (
        ("model", "devices"),
        ("accessibility", "accessibility services"),
        ("size", "screen sizes"),
        ("refresh_hz", "refresh rates"),
        ("animator_scale", "animation speeds"),
    )
    for what, name in settings:
        if len({result["device"][what] for result in results}) > 1:
            print(f"These results come from different {name}, so they can't be compared.\n")
    for result in results:
        astray = sorted({key for run in result["runs"] for key, part in run.items() if part["steps_left"] != 1})
        if astray:
            print(f"{result['label']}: presses were dropped or moved twice in {', '.join(astray)}.\n")
    width = max(12, *(len(result["label"]) for result in results))
    print(f"{'':12} {'':{width}}  frames  janky   late  (runs)         P50   P95   P99 ms")
    tables = [dict(rows_of(result)) for result in results]
    rows = dict.fromkeys(row for table in tables for row in table)
    for row in rows:
        for result, table in zip(results, tables):
            figures = table.get(row)
            if not figures:
                continue
            low, high = figures["late_range"]
            print(
                f"{row:12} {result['label']:{width}}  {figures['frames']:6d}  {figures['janky']:5.1%}  "
                f"{figures['late']:5.1%}  ({low:5.1%}-{high:5.1%})  {figures['p50']:4d}  {figures['p95']:4d}  {figures['p99']:4d}",
            )
    print("\nProcessor time per pass, in ms, median of the runs (range of the total)")
    print(f"{'':12} {'':{width}}    main  render   other   total")
    for row in ("cold/all", "warm/all"):
        for result, table in zip(results, tables):
            if row not in table:
                continue
            cpu = table[row]["cpu"]
            totals = [sum(run.values()) for run in cpu]
            kinds = "  ".join(f"{statistics.median(run[kind] for run in cpu):6.0f}" for kind in ("main", "render", "other"))
            print(
                f"{row:12} {result['label']:{width}}  {kinds}  {statistics.median(totals):6.0f}"
                f"  ({min(totals):.0f}-{max(totals):.0f})",
            )
    print("\nWhere the average warm frame's time goes, in ms (up to 120 frames of each part)")
    names = [stage for stage, _, _ in STAGES]
    print(f"{'':{width}}  " + " ".join(f"{name:>7}" for name in names))
    for result, table in zip(results, tables):
        stages = table.get("warm/all", {}).get("stages")
        if stages:
            print(f"{result['label']:{width}}  " + " ".join(f"{stages[name]:7.1f}" for name in names))


def verdict(base, change):
    """Calls a difference only when no run of one build overlaps the other's."""

    def compare(a, b):
        if max(b) < min(a):
            return "better"
        if min(b) > max(a):
            return "worse"
        return "no clear difference"

    if any(part["steps_left"] != 1 for side in (base, change) for run in side["runs"] for part in run.values()):
        return "presses were dropped or moved twice, so the builds didn't do the same work; run it again"
    if min(len(base["runs"]), len(change["runs"])) < 2:
        return "one run each can't tell a difference from noise; use --runs 3 or more"
    a, b = dict(rows_of(base))["warm/all"], dict(rows_of(change))["warm/all"]
    cpu = [[sum(run.values()) for run in side["cpu"]] for side in (a, b)]
    return f"late frames {compare(a['late_range'], b['late_range'])}, processor time {compare(*cpu)}"


def save(path, value):
    if path:
        with open(path, "w", encoding="utf-8") as file:
            json.dump(value, file)
        print(f"Saved {path}")


def load(path):
    with open(path, encoding="utf-8") as file:
        value = json.load(file)
    return value if isinstance(value, list) else [value]


def command_run(args, device):
    if args.compile:
        compile_with_profile(device, args.package)
    result = {
        "label": args.label or args.package,
        "device": device.describe(),
        "app": installed_build(device, args.package),
        "runs": [],
    }
    for number in range(args.runs):
        print(f"Run {number + 1} of {args.runs}", file=sys.stderr)
        result["runs"].append(checked_run(device, args))
    print(f"{result['device']}\n{result['app']}\n")
    print_report([result])
    save(args.out, result)


def command_compare(args, device):
    for apk in args.apks:
        check_package(apk, args.package)
    description = device.describe()
    builds = [
        {"label": os.path.splitext(os.path.basename(apk))[0], "device": description, "runs": []} for apk in args.apks
    ]
    for number in range(args.runs):
        # Each round starts with the next build, so none always gets the warmer device.
        for turn in range(len(builds)):
            index = (number + turn) % len(builds)
            build = builds[index]
            print(f"Round {number + 1} of {args.runs}: {build['label']}", file=sys.stderr)
            install(device, args.apks[index], args.package)
            build["app"] = installed_build(device, args.package)
            # The first pass after an install builds every shader the app draws with. Later starts load them.
            checked_run(device, args, PASSES[:1])
            time.sleep(SHADERS_SAVED_SECONDS)
            build["runs"].append(checked_run(device, args))
    print(f"{description}\n")
    print_report(builds)
    print()
    for build in builds[1:]:
        print(f"{build['label']} against {builds[0]['label']}, warm: {verdict(builds[0], build)}")
    save(args.out, builds)


def count(text):
    number = int(text)
    if number < 1:
        raise argparse.ArgumentTypeError("must be 1 or more")
    return number


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    def on_device(name, text):
        command = commands.add_parser(name, help=text)
        command.add_argument(
            "-s", "--serial", default=os.environ.get("SILO_DEVICE_SERIAL"),
            help="adb device serial (defaults to SILO_DEVICE_SERIAL)",
        )
        command.add_argument(
            "--package", default=SILO,
            help=f"app package to time (default: {SILO}; use {SILO}.bench for -PsiloApplicationIdSuffix=.bench)",
        )
        command.add_argument("--runs", type=count, default=1, help="runs per build (default: 1; use 3+ for compare)")
        command.add_argument("--first-screen", type=float, default=4, help="seconds to wait for the first screen, and again after --prelude")
        command.add_argument(
            "--prelude", type=str.split, default=[],
            help="space-separated keys to press first, for an app that doesn't open on its first card, such as 'KEYCODE_DPAD_DOWN'",
        )
        command.add_argument("--part", action="append", choices=PARTS, help="time only this part of a pass; repeatable")
        command.add_argument("--out", help="save the result as JSON")
        return command

    run = on_device("run", "time the installed app")
    run.add_argument("--label", help="name to show in the report (defaults to --package)")
    run.add_argument("--compile", action="store_true", help="compile the app with its baseline profile first")
    compare = on_device("compare", "time several APKs of one app, taking turns")
    compare.add_argument("apks", nargs="+", help="APKs to compare; the first is the baseline")
    report = commands.add_parser("report", help="print saved results side by side")
    report.add_argument("files", nargs="+", help="JSON files written by --out")

    args = parser.parse_args()
    try:
        if args.command == "report":
            print_report([result for path in args.files for result in load(path)])
        else:
            {"run": command_run, "compare": command_compare}[args.command](args, Device(args.serial))
    except (BenchmarkError, subprocess.TimeoutExpired) as error:
        sys.exit(f"ERROR: {error}")


if __name__ == "__main__":
    main()
