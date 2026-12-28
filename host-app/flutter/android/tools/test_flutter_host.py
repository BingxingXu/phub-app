"""Run the isolated community arm64 tests on a Pad, or validate their saved logs."""
import argparse
from pathlib import Path
import re
import subprocess

APP = "com.mydeepdesign.phub.community.minigametest"
PREFIX = "com.mydeepdesign.phub."
RUNNER = f"{APP}.test/androidx.test.runner.AndroidJUnitRunner"
RUNTIMES = ("lynx", "webview", "phaser", "godot")


def cases(include_split=True):
    if include_split:
        yield "split", ("SplitTracksDeviceTest",), {}
    yield "native", ("HostVideoLayoutTest", "VideoLibraryTest",
                     "GodotTaskDeviceTest#twoSlotsAndOneGodotDocument"), {"godot": "orbit-tap"}
    yield "business", ("FlutterRuntimeTest#businessShell", "RigChatProviderTest",
                       "RigGameDeviceTest"), {"shell": "rig"}
    for name in RUNTIMES:
        yield f"post-{name}", ("FlutterRuntimeTest#sessionOutlivesFlutter",), {
            "runtime": name, "holdMs": "3200"}
    yield "cards", ("FlutterRuntimeTest#threeCardsWithoutAnEngine",), {"cards": "3", "holdMs": "3000"}


def service_cases():
    install = "ServiceInstallInstrumentedTest#"
    yield "service", ("SessionServiceTest", "AgentSessionRecoveryTest", "ScoreboardHostTest",
                      "ServiceAgentIntegrationTest#scoreboard", install + "uninstall_open_race",
                      install + "tampered_file_open_fails", install + "concurrent_install_dedup",
                      install + "other_account_cannot_verify"), {}
    for phase, method in (("commit", "install_commit_restart"),
                          ("interrupt", "interruption_no_installed")):
        for action in (phase, "verify"):
            yield f"service-{phase}-{action}", (install + method,), {"installPhase": action}


def verify(name, text, log=None):
    summary = re.search(r"^OK \((\d+) tests?\)$", text, re.M)
    if not summary or re.search(r"^INSTRUMENTATION_STATUS_CODE: -", text, re.M):
        raise ValueError(f"{name} failed, was skipped or did not finish")
    count = int(summary[1])
    if count < {"business": 4, "native": 13, "split": 8, "service": 22, "entry": 4}.get(name, 1):
        raise ValueError(f"{name} ran only {count} tests")
    if name in ("roles", "conversation"):
        cases = {"guestRoleEditors"} if name == "roles" else {
            "guestIndependentThread", "visibleRolesNewestFirstWithBoundedPreviewsAndIsolatedSessions",
            "draftIsReusableUntilFirstWriteAndRevokedOnClear"}
        completed = set(re.findall(r"^INSTRUMENTATION_STATUS: test=(\w+)\nINSTRUMENTATION_STATUS_CODE: 0$", text, re.M))
        markers = ("ROLE role.create saved and refreshed flutter=1", "ROLE role.edit saved and refreshed flutter=1",
                   "ROLE long press edit and direct chat opened", "SHELL capture=files/flutter-pages/roles.png") if name == "roles" else ()
        if completed != cases or count != len(cases):
            raise ValueError(f"Unexpected {name} cases: {completed}")
        for marker in markers:
            if marker not in text:
                raise ValueError(f"Missing {marker}")
    if name == "profile":
        expected = {"account", "appearance", "language", "model", "voice", "lexicon", "api", "videos", "storage", "network"}
        returned = re.findall(r"PROFILE returned=profile\.(\w+) back=1 flutter=1\b", text)
        if set(returned) != expected or len(returned) != len(expected):
            raise ValueError(f"Unexpected guest settings returns: {returned}")
        if count != 1 or set(re.findall(r"SHELL capture=files/flutter-pages/(\w+)\.png", text)) != expected:
            raise ValueError("Missing Flutter settings screenshots")
    if name == "settings" and (count != 1 or "test=scopedSettingsAndUnissuedHandles" not in text):
        raise ValueError("Missing account and device isolation checks")
    if name == "voice-replay":
        duration = re.search(r"VOICE replay stopped completedMs=(\d+) setting=unchanged history=unchanged", text)
        if not duration or int(duration[1]) < 350 or "SHELL capture=files/flutter-pages/replay.png" not in text:
            raise ValueError("Missing isolated voice stop, completion or isolation check")
    if name in ("independent", "voice-replay"):
        if count != 1 or "THREAD guest independent Rig=12 restored=4 default=unchanged" not in text:
            raise ValueError("Missing restored independent thread and isolation check")
    if name == "pages":
        captures = re.findall(r"SHELL capture=files/flutter-pages/(\w+)\.png", text)
        if count not in (2, 3) or set(captures) != {"chat", "apps", "devices", "profile"}:
            raise ValueError(f"Incomplete page captures: {captures}")
    if name == "full-game":
        if count != 1 or log is None or "test=fullLocalWatchFromOpeningToVerdict" not in text:
            raise ValueError("Expected the full local game, starting at turn one")
        stages = re.findall(r"RADIO \+\d+ms (start|finish) seat ([A-D])$", text, re.M)
        expected = [(stage, seat) for seat in "ABCD" * 3 for stage in ("start", "finish")]
        if stages != expected:
            raise ValueError("Expected twelve completed model decisions in seat order")
        script = Path(__file__).with_name("replay_silent_seven.ts")
        subprocess.run(["bun", str(script), str(log.resolve())], check=True)
    if name == "seats":
        required = {"cancelledResultCannotSurviveAbort", "sealedBallotResumesAndCommitsOnce", "twoSeats"}
        completed = set(re.findall(r"^INSTRUMENTATION_STATUS: test=(\w+)\nINSTRUMENTATION_STATUS_CODE: 0$", text, re.M))
        if not required.issubset(completed):
            raise ValueError(f"Missing completed cases: {required - completed}")
    if name == "split":
        for marker in ("AVC + AAC first frame", "revoked; replay refused", "corrupt audio rejected",
                       "paused replacement retained", "new title reset", "undeclared audio denied",
                       "return paused=true denied=false newTitle=false", "return paused=false denied=true",
                       "return paused=false denied=false newTitle=true", "return paused=false denied=false newTitle=false"):
            if f"SplitTracks {marker}" not in text:
                raise ValueError(f"Missing {marker}")
    if name in ("business", "pages"):
        for marker in ("SHELL navigation=", "SHELL guest arithmetic=pass", "SHELL history=restored engines=0"):
            if marker not in text:
                raise ValueError(f"Missing {marker}")
    if name.startswith("post-"):
        runtime = name.removeprefix("post-")
        backend = "native" if runtime == "phaser" else runtime
        task = None
        for phase, engines in (("DETACHED", 0), ("FOCUSED", 1), ("CLOSED", 0)):
            record = re.search(rf"{phase} runtime={runtime} task=(\d+) pid=(\d+) "
                               rf"activity=\S+ backend={backend} engines={engines}\b", text)
            if not record or (task and task != record.groups()):
                raise ValueError(f"{runtime} lost its task or process during {phase}")
            task = record.groups()
    if name == "cards":
        switches = re.findall(r"SWITCH runtime=(\w+) task=(\d+) pid=(\d+) engines=0", text)
        if ({row[0] for row in switches} != {"lynx", "webview", "godot"} or
                any(len({row[i] for row in switches}) != 3 for i in (1, 2))):
            raise ValueError("Expected three independent tasks with no Flutter engine")
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--serial", help="Physical Pad with both test APKs installed")
    mode.add_argument("--replay", action="store_true", help="Only read the saved logs")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--parity-runtime", action="store_true",
                       help="Check entry, grants and native tasks using the isolated parity APK")
    group.add_argument("--parity", action="store_true",
                       help="Run isolated guest role, sharing and conversation checks without a model")
    group.add_argument("--pages", action="store_true",
                       help="Inspect guest settings, exercise persisted chat and capture Flutter surfaces")
    group.add_argument("--full-game", action="store_true",
                       help="Play 9 rounds in isolated QuickJS and verify the committed choices with Bun")
    group.add_argument("--voice-replay", action="store_true",
                       help="Play a local assistant reply on the guest device, stop it and replay to completion")
    group.add_argument("--seats", action="store_true",
                       help="Only run local Rig session, sealed ballot and cancellation tests")
    group.add_argument("--entry", action="store_true",
                       help="Only run launch, debug route and grant recovery tests")
    group.add_argument("--services", action="store_true",
                        help="Only run isolated service, grant and installation restart tests")
    group.add_argument("--legacy", action="store_true",
                        help="Replay pre-split logs without split.log")
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.legacy and (not args.replay or (args.directory / "split.log").exists()):
        parser.error("--legacy requires pre-split logs and --replay")
    if args.serial:
        args.directory.mkdir(parents=True, exist_ok=False)
    total = 0
    runner = RUNNER
    if args.parity or args.parity_runtime:
        runner = "com.mydeepdesign.phub.community.parity.minigametest.test/androidx.test.runner.AndroidJUnitRunner"
    if args.parity_runtime:
        suite = [("entry", ("FlutterEntryDeviceTest",), {"p2Routes": "yes"})]
        suite.extend(case for case in cases() if case[0].startswith("post-") or case[0] == "cards")
        label = "entry, service grants, four renderer lifecycles and independent tasks"
    elif args.parity:
        options = {"shell": "rig", "pages": "yes"}
        suite = [("settings", ("FlutterSettingsDeviceTest#scopedSettingsAndUnissuedHandles",), {}),
                 ("profile", ("FlutterRuntimeTest#guestProfilePages",), options),
                 ("conversation", ("BusinessConversationTest", "FlutterRuntimeTest#guestIndependentThread"),
                  options),
                 ("roles", ("FlutterRuntimeTest#guestRoleEditors",), {**options, "roles": "yes"})]
        label = "Flutter settings, isolation, guest role and conversation checks"
    elif args.pages:
        options = {"shell": "rig", "pages": "yes"}
        suite = [("profile", ("FlutterRuntimeTest#guestProfilePages",), options),
                 ("pages", ("BusinessConversationTest", "FlutterRuntimeTest#businessShell"), options)]
        if args.serial or (args.directory / "independent.log").exists():
            suite.append(("independent", ("FlutterRuntimeTest#guestIndependentThread",), options))
            label = "page tests (10 settings, 4 Flutter surfaces, default and independent chat restoration)"
        else:
            label = "legacy page tests without independent chat"
    elif args.voice_replay:
        suite = [("voice-replay", ("FlutterRuntimeTest#guestIndependentThread",),
                  {"shell": "rig", "pages": "yes", "replayVoice": "yes"})]
        label = "local assistant replay, manual stop and thread restoration"
    elif args.full_game:
        suite = [("full-game", ("RigSessionDeviceTest#fullLocalWatchFromOpeningToVerdict",), {})]
        label = "complete local Rig game"
    elif args.seats:
        suite = [("seats", ("RigSessionDeviceTest#cancelledResultCannotSurviveAbort",
                            "RigSessionDeviceTest#sealedBallotResumesAndCommitsOnce",
                            "RigGameDeviceTest"), {})]
        label = "local Rig session tests"
    elif args.services:
        suite = service_cases()
        label = "service test executions"
    elif args.entry:
        suite = [("entry", ("FlutterEntryDeviceTest",), {"p2Routes": "yes"})]
        label = "entry and grant tests"
    else:
        suite = cases(not args.legacy)
        label = f"tests across {len(RUNTIMES)} runtimes"
    for name, classes, options in suite:
        log = args.directory / f"{name}.log"
        if args.serial:
            command = ["adb", "-s", args.serial, "shell", "am", "instrument", "-w", "-r"]
            for key, value in options.items():
                command.extend(["-e", key, value])
            command.extend(["-e", "class", ",".join(PREFIX + cls for cls in classes), runner])
            with log.open("x") as out:
                subprocess.run(command, check=True, stdout=out, timeout=600 if args.full_game else 300)
        count = verify(name, log.read_text(), log)
        if name == "pages" and count != 3 and len(suite) == 3:
            raise ValueError("Expected both native thread checks and the live chat check")
        total += count
    print(f"Passed {total} {label}")


if __name__ == "__main__":
    main()
