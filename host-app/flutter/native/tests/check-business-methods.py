"""Check source contracts only. This does not exercise native implementations."""
from pathlib import Path
import hashlib
import json
import re
import sys
import subprocess


ROOT = Path(__file__).resolve().parents[2]
CHANNEL = "phub/business/v1"
ANDROID = "android/app/src/flutterHost/java/com/mydeepdesign/phub/BusinessChannel.kt"
HANDLERS = {
    "macOS": "macos/Runner/MacBusiness.swift",
    "iOS": "ios/Runner/DeviceBusiness.swift",
    "Windows": "windows/helpers/business/business.cpp",
}


def source(path):
    return (ROOT / path).read_text(encoding="utf-8")


def baseline():
    body = source(ANDROID).split("when (call.method) {", 1)[1].split("else -> return@launch", 1)[0]
    # Grouped Kotlin labels can span lines. Ignore strings inside branch bodies.
    labels = re.findall(r'^\s*("[^"]+"(?:\s*,\s*"[^"]+")*)\s*->', body, re.M)
    names = set(re.findall(r'"([^"]+)"', ",".join(labels)))
    if not {"state", "hostManagement", "roleData", "modelAccess", "speakText"} <= names or len(labels) != body.count("->"):
        raise ValueError("Review the Android dispatch format before comparing methods")
    return names


def handlers(path):
    text = source(path)
    if path.endswith(".cpp"):
        return set(re.findall(r'\bmethod\s*==\s*"([^"]+)"', text))
    names = set(re.findall(r'\bcall\.method\s*==\s*"([^"]+)"', text))
    # Only case labels at the indentation of the method switch count.
    indent = re.search(r"^( *)switch call\.method \{", text, re.M).group(1)
    labels = re.findall(r'^' + indent + r'case ("[^"]+"(?:\s*,\s*"[^"]+")*)\s*:', text, re.M)
    return names | set(re.findall(r'"([^"]+)"', ",".join(labels)))


def video_actions():
    android = source("../plugins/phub_media/android/src/main/kotlin/com/mydeepdesign/phub/FlutterSettingsVideo.kt")
    dispatch = android.split("when (action) {", 1)[1].split("else -> throw BusinessFailure", 1)[0]
    labels = re.findall(r'^        ("[^"]+"(?:,\s*"[^"]+")*) ->', dispatch, re.M)
    settings = source(ANDROID.replace("BusinessChannel.kt", "FlutterSettings.kt"))
    player = re.search(r'page == "profile.videos" && action in setOf\(([^)]+)\)\)\s*\{\s*return playback\.handle\(', settings)
    if not player:
        raise ValueError("Review Android playback routing")
    return set(re.findall(r'"([^"]+)"', ",".join(labels) + "," + player.group(1)))


def audio_layout():
    analyzer = source("../debug-verifier-overlay/HostAudioAnalyzer.kt")
    timeline = source("../debug-verifier-overlay/HostAudioTimeline.kt")
    tagger = source("native/voice/audio.inc")
    journal = source("native/voice/analysis_cache.inc")

    def fields(text, pattern):
        return re.search(pattern, text).group(1).replace(" ", "").split(",")

    android_ids = fields(analyzer, r"labels = intArrayOf\(([^)]+)\)")
    android_keys = fields(timeline, r"listOf\(([^)]+)\)")
    native_ids = fields(tagger, r"int labels\[\]=\{([^}]+)\}")
    native_keys = fields(journal, r"names\[\]=\{([^}]+)\}")
    if (len(android_ids) != 7 or len(android_keys) != 7 or android_ids != native_ids
            or android_keys != native_keys):
        raise ValueError("Audio classification layout diverges from Android")
    print("Audio event labels 7/7")


def service_exports():
    symbols = {"phub_service_open", "phub_service_step", "phub_service_close"}
    for path, prefix in (
        ("../native/service-runtime/video/src/lib.rs", "extern \"C\" fn "),
        ("../native/service-runtime/video/video_hooks.h", ""),
        ("lib/host/services/service_worker.dart", "'"),
        ("native/ServiceRuntime.xcconfig", "-Wl,-u,_"),
        ("windows/runner/CMakeLists.txt", "/EXPORT:"),
    ):
        text = source(path)
        for name in symbols:
            if prefix + name not in text:
                raise ValueError(f"{path} missing {name}")
    for path in HANDLERS.values():
        if '"builtInServices"' not in source(path):
            raise ValueError(f"{path} missing built-in service inventory")
    print("MiniService exports 3/3")


def demo_contract():
    root = ROOT / "../../shared/fixtures/android"
    mini, package = root / "example-miniapp", root / "example-service"
    manifest = json.loads((package / "manifest.json").read_text())
    dependency, = json.loads((mini / "service-dependencies.json").read_text())["dependencies"]
    rust = source("../native/service-runtime/video/src/demo.rs")
    catalog = source("lib/host/services/service_catalog.dart")
    packaged = ROOT / "../../../miniapps/service-demo/src/service-dependencies.json"
    if packaged.is_file() and json.loads(packaged.read_bytes())["dependencies"] != [dependency]:
        raise ValueError("Staged demo dependency differs from the verified release")
    if 'dependency?.matches(m) == true' not in catalog or "m['serviceId'] == id" not in catalog or "f['sha256'] == digest" not in catalog:
        raise ValueError("Installed release must match the verified app dependency")
    for path in ("ios/LynxHost/PHLynxController.mm", "native/services/desktop_demo.h",
                 "native/services/demo.h", "../native/service-runtime/video/src/demo.rs"):
        if "phub_demo_bind(" not in source(path):
            raise ValueError(f"Missing page binding in {path}")
    for name in (mini / "main.lynx.bundle", package / "manifest.json"):
        digest = hashlib.sha256(name.read_bytes()).hexdigest()
        if digest not in rust:
            raise ValueError(f"Review changed service fixture {name}")
        if name.suffix == ".bundle" and digest not in source("windows/helpers/lynx/CMakeLists.txt"):
            raise ValueError("Windows demo template digest mismatch")
    for entry in manifest["files"]:
        data = (package / entry["path"]).read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if len(data) != entry["bytes"] or digest != entry["sha256"]:
            raise ValueError("Demo file mismatch")
        if entry["path"] == manifest["apiFile"] and digest != dependency["digest"]:
            raise ValueError("Demo API mismatch")
        if entry["path"] == manifest["entrypoint"] and digest not in rust:
            raise ValueError("Demo code mismatch")
    android = source("android/app/src/communityDebug/java/com/mydeepdesign/phub/ExampleActivity.kt")
    expected = set(re.findall(r"@LynxMethod fun (services\w+)", android))
    if expected != {"servicesOpen", "servicesInvoke", "servicesClose"}:
        raise ValueError("Review Android communityDebug bridge")
    if "fun servicesGetInstallation(" not in source("../debug-verifier-overlay/HostServiceModule.kt"):
        raise ValueError("Review Android installation status dispatch")
    expected.add("servicesGetInstallation")
    for path in ("ios/LynxHost/PHLynxController.mm", "native/services/desktop_demo.h"):
        if expected != set(re.findall(r'"(services\w+)"', source(path))):
            raise ValueError(f"Demo bridge mismatch in {path}")
    print("Community demo fixture and installed service bridge 4/4")


def model_read():
    for legacy, marker in (("macos/Runner/MacDevices.swift","CBCentralManagerDelegate"),
                           ("windows/helpers/business/ble.h","class BleSession")):
        if marker in source(legacy):
            raise ValueError(f"Duplicate BLE controller in {legacy}")
    for path in ("lib/host/services/ble_manager.dart",):
        code = source(path)
        for short in ("180a", "2a24"):
            if f"0000{short}-0000-1000-8000-00805f9b34fb" not in code:
                raise ValueError(f"Standard model UUID missing in {path}")
        if "modelBytes" not in code or "128" not in code:
            raise ValueError(f"Review model number read in {path}")
    print("Shared BLE Model Number identifiers and single session ownership")


def playback_contract():
    # Windows splits the clock, account-scoped adapter and asynchronous Rig reply.
    for path, fields in (
        ("macos/Runner/VideoPreparation.swift", ("watch", "positionMs", "history", "evidence", "persona", "bullet", "title")),
        ("windows/helpers/business/video_watch.h", ("persona", "title")),
        ("../plugins/phub_media/windows/watch_clock.h", ("watch", "positionMs", "history", "evidence", "analysis")),
        ("../plugins/phub_media/windows/watch_agent.h", ("bullet", "model")),
    ):
        for field in fields:
            if f'"{field}"' not in source(path):
                raise ValueError(f"Missing Rig watch field {field} in {path}")
    for path, forbidden in (
        ("../debug-verifier-overlay/WatchPreparation.kt", ("VideoPrepAgent(", "VideoDownload(", "RigGameExchange(", "fun show(")),
        ("../debug-verifier-overlay/HostVideoView.kt", ("fun prepRequest(", "fun sampleWatchFrame(")),
        ("lib/main.dart", ("watchAsrMain", "phub/watch-asr")),
    ):
        if any(name in source(path) for name in forbidden):
            raise ValueError(f"Online preparation must remain read-only in {path}")
    for path in ("macos/Runner/VideoPreparation.swift", "windows/helpers/business/video_preparation.h"):
        for field in ("offsetMs", "meta", "videoPreparation"):
            if f'"{field}"' not in source(path):
                raise ValueError(f"Missing video preparation field {field} in {path}")
    baseline = source("../debug-verifier-overlay/HostVideoUI.kt")
    fields = {"timeupdate", "current", "duration"}
    for path, text in (
        ("Android", baseline),
        ("iOS", source("ios/LynxHost/PHLynxController.mm")),
        ("macOS", source("native/apple/MacBridge.h")),
        ("Windows", source("windows/helpers/lynx/video.h")),
    ):
        if not all(f'"{name}"' in text for name in fields):
            raise ValueError(f"Review {path} player timeline event")
    for path in ("macos/Runner/AppleVideos.swift", "windows/helpers/business/videos.h"):
        for field in ("analysisBusy", "onPower", "networkConstraint", "rigWatch", "playPrepared", "destination"):
            if f'"{field}"' not in source(path):
                raise ValueError(f"Missing {field} in {path}")
    for path in ("native/Runner.mm", "ios/LynxHost/PHLynxController.mm", "windows/helpers/lynx/main.cpp"):
        if "phubPageToolV1" not in source(path):
            raise ValueError(f"Missing tool event in {path}")
    for path in ("native/apple/PHVideoDownloads.h", "windows/helpers/lynx/downloads.h"):
        for name in ("page.metaInfo", "register", "media", "resolve"):
            if f'"{name}"' not in source(path):
                raise ValueError(f"Missing {name} in {path}")
    print("Playback timeline fields, page metadata bridge and analysis queue flags")


def rig_contract():
    # These edges are intentionally explicit. A bundled Rust archive alone
    # says nothing about the path taken by production chat or game turns.
    android = "../debug-verifier-overlay/"
    plugin = "../plugins/phub_agent/android/src/main/kotlin/com/mydeepdesign/phub/"
    edges = {
        "lib/host/services/business.dart": ("agent.run(", "_call<Map>('roleData'", "_call<Map>('modelAccess'", "transport.generate(", "streaming.append(piece)"),
        "lib/host/services/role_transport.dart": ("phub_provider", "runLocalModel("),
        "lib/host/services/role_chat.dart": ("runRigSkill(", "contextTool:", "roleSystem: context.system", "history: context.history", "onDelta("),
        "lib/host/services/rig_skill.dart": ("phub_skill_start", "phub_skill_step", "phub_skill_free"),
        "lib/host/widgets/chat/transcript.dart": ("textStreamMessageBuilder:", "customMessageBuilder:"),
        plugin + "BusinessChat.kt": ("roleData(", "modelAccess(", "verifiedAccess(", "projectorFile.absolutePath"),
        "lib/host/services/local_model.dart": ("phub_llama_v2", "phub_local_start", "phub_local_poll", "phub_local_free"),
        "../native/rig-runtime/src/llama.rs": ("api.tokenize", "api.decode", "api.sample", "api.piece"),
        "android/app/src/main/cpp/llm.cpp": ("llama_api.h",),
        "windows/helpers/business/llama_api.cpp": ("llama_api.h",),
        "../native/rig-runtime/macos.sh": ("phub_llama_v2",),
        "ios/build-rig.sh": ("phub_llama_v2",),
        "lib/host/services/chat_ffi.dart": ("phub_chat_data", "phub_chat_free"),
        "lib/host/services/chat_store.dart": ("await chatData(",),
        "../native/rig-runtime/src/conversation.rs": ("role_context::chat(",),
        plugin + "RigChatProvider.kt": ("RigTurn {", '"stream"'),
        android + "HostCharacterChat.kt": ("RigChatProvider(selected)",),
        android + "HostAgentAction.kt": ("RigSeatChoices(input).decide", "rigStructuredTurn(input.toString(), call)"),
        "../../sdk/godot/phub.gd": ('ClassDB.class_call_static("PhubRig", "exchange"', "PHUB_PUBLISH ", "PHUB_AGENT ", "published.emit(state)"),
        "../native/rig-runtime/src/gd_bridge.rs": ("phub_godot_init", "struct PhubRig", "fn phub_godot_poll(", "fn phub_godot_command("),
        "../native/rig-runtime/src/gd_pipe.rs": ("fn phub_godot_request(", "fn phub_godot_serve(", "phub_game_run("),
        android + "RigGamePipe.kt": ("external fun serve(", "external fun request(", "external fun command("),
        android + "GodotGameActivity.kt": ("getPluginGDExtensionLibrariesPaths", "inference.poll()", "inference.command("),
        "native/godot/PhubGame.gd": ("GDExtensionManager.load_extension", 'ClassDB.class_call_static("PhubRig"'),
        "native/godot/Runner.mm": ("phub_godot_open(", "phub_godot_write(", "phub_godot_read("),
        "windows/runner/runtime_manager.cpp": ("phub_godot_open(", "phub_godot_write(", "phub_godot_read("),
        "ios/GodotNative/Orbit.gd": ('ClassDB.class_call_static("PhubRig"',),
        "ios/Runner/PHOrbitController.mm": ('"phub_godot_init"', '"phub_godot_command"', '"phub_godot_poll"'),
        android + "HostGameCompanion.kt": ("generate(gameRequest(", "rigStructuredTurn(", "activity.inference.generate("),
        android + "HostAgentContext.kt": ("RigGame.Companion::session", "session.begin(", "session.finish("),
        android + "GodotTurn.kt": ('session.step("publish"', 'session.step("arm"', 'session.step("commit"'),
        android + "RigGameTurn.kt": ("class RigGame(", "class RigGameSession", "external fun run(", '"cancelled"', '"model"', '"service"'),
        "android/app/proguard-rules.pro": ("-keep class com.mydeepdesign.phub.RigGame {",),
        android + "GameModelSelection.kt": ("RigGame(call)", "RigGameProvider"),
        android + "LocalCompanion.kt": ("RigGame(call).turn(request)",),
        "../native/rig-runtime/jni.cpp": ('"libphub_rig_runtime.so"', '"phub_rig_run"', '"phub_game_run"', '"phub_provider"', '"phub_llama_v2"'),
        "../native/rig-runtime/src/game.rs": ("fn phub_game_run(", "skill::dispatch(input, true)", "llama::game(", "session::step(", "role_context::identity(", "role_context::game_context("),
        "../native/rig-runtime/src/game_session.rs": ("struct GameSession", "Some(\"consume\")", "Some(\"finish\")"),
        "android/app/src/main/java/com/mydeepdesign/phub/RigSearch.kt":
            ('"web_search"', '"searchAvailable"', "revision == grant"),
        "../native/rig-runtime/src/search.rs": ('"web_search"', '"enabled"', '"context"'),
        "windows/helpers/business/rig_search.inc": ('"web_search"', "phub_rig_run(", "self.Current()",
                                                   "WINHTTP_DISABLE_REDIRECTS", "WINHTTP_DISABLE_COOKIES"),
        "windows/helpers/business/account.cpp": ('#include "rig_search.inc"', 'Lookup(owner, "game", title, closed)'),
        "windows/helpers/lynx/live_coach.h": ("LiveWire::Start(owner,title)", "wire_->Read(background)", "protocol_.Receive(now,frame,background)"),
        android + "HostLiveCoach.kt": ('"coach"', 'decide("poll"', 'decide("event"', 'decide("config"'),
        "../native/rig-runtime/src/lib.rs": ('req["mode"] == "coach"', "coach::step(req)"),
        "../native/rig-runtime/src/coach.rs": ("fn phub_rig_coach(", "c.gate.receive(", '"interrupt"', '"speak"'),
        "../native/rig-runtime/agent-dylib.sh": ("_phub_rig_coach",),
        "../native/rig-runtime/macos.sh": ("agent-dylib.sh", "libPHubRig.dylib"),
        "ios/build-rig.sh": ("-exported_symbol,_phub_rig_coach",),
        "macos/Runner/MacLiveCoach.swift": ('"phub_rig_coach"', 'decide(c, "poll"', 'decide(c, "event"', 'decide(c, "config"'),
        "ios/Runner.xcodeproj/project.pbxproj": ("MacLiveCoach.swift in Sources",),
        "windows/helpers/lynx/coach_protocol.h": ("phub_rig_coach(", 'Decide(now,"poll"', 'Decide(now,"event"', 'Decide(now,"config"'),
        android + "HostLiveAgent.kt": ("RigTurn {", '"voice"', '"completed"'),
        android + "DownloadPrep.kt": ("VideoPrepAgent(", "agent.prepare("),
        android + "WatchSession.kt": ("RigWatchTurn.run(", "preparation.evidence("),
        "../plugins/phub_media/android/src/main/kotlin/com/mydeepdesign/phub/FlutterSettingsVideo.kt":
            ("RigWatchTurn.run(", "video.evidence(", "prep.start(", "VideoLibrary.lookup("),
        android + "VideoPrepAgent.kt": ("RigTurn {", '"video"'),
        android + "RigWatchTurn.kt": ("RigTurn {", '"watch"'),
        "macos/Runner/MacBusiness.swift": ("rig.chatAvailable", "store.channelModelAccess("),
        "macos/Runner/MacRig.swift": ("Helpers/PHubRig", "phub_provider"),
        "windows/helpers/business/cloud_chat.h": ("phub_provider(",),
        "native/lynx/PHGameAgent.mm": ('"phub_game_run"', '"phub_llama_v2"', '_session.step(', '@"finish"', '@"cancel"'),
        "native/godot/AgentPage.h": ('step(@"publish"', 'step(@"consume"'),
        "ios/Runner/DeviceBusiness.swift": ("readCounter", "store.channelModelAccess(", "PHRunScore("),
        "ios/Runner/PHRig.mm": ("PHRunScore(",),
        "windows/helpers/business/business.cpp": ("local::VerifyModel(", "modelAccess"),
        "windows/helpers/lynx/pilot.h": ("job->Begin(", "job->Start(", "make_unique<LiveCoach>(owner_,table_.title,data)"),
        "windows/helpers/godot_pilot.h": ("job->Begin(", "job->Start("),
        "windows/helpers/business/game_rig.h": ("phub_game_run(", "phub_llama_v2()", 'request["op"]="session"'),
        "windows/helpers/business/game_work.h": ("VerifyModel(", "rig.Run(request)", "CloudChat(", "policy.Begin(", "policy->Finish(", "policy->Cancel("),
        "windows/helpers/business/turn.cpp": ('"score"', "Infer(command"),
        "macos/Runner/VideoPreparation.swift": ("phub_video_chunk(",),
        "windows/helpers/business/video_watch.h": ("turn->Run(input,phub_video_chunk)", "clock_.Tick("),
        "../plugins/phub_media/windows/watch_agent.h": ("auto size=rig(", "turn.Model(", "turn.Current()"),
        "windows/helpers/business/video_preparation.h": ("phub_video_chunk(",),
    }
    for path in ("../native/rig-runtime/mac-chat.mm",
                 "ios/Runner/PHRig.mm", "windows/helpers/business/turn.cpp", "native/voice/speech.cpp"):
        edges[path] = (*edges.get(path, ()), "phub_rig_run(")
    for path in ("native/godot/PhubGame.gd", "ios/GodotNative/Orbit.gd", "../../sdk/godot/phub.gd"):
        if any(legacy in source(path) for legacy in ("_host.publish(", "_host.agent_context(", "func agent_context(")):
            raise ValueError(f"Retired Godot plugin transport in {path}")
    for path, names in {
        "../native/rig-runtime/jni.cpp": ("RigTaskNative_call", "phub_task_call", "phub_task_free"),
        "../native/rig-runtime/src/tasks/mod.rs": ("fn phub_task_call(", "fn phub_task_free("),
        android + "RigAgentBridge.kt": ("RigTaskClient(",),
        "windows/helpers/business/task_host.h": ("phub_task_call", "phub_task_free"),
        "macos/Runner/MacAccount.swift": ("phub_task_call", "phub_task_free", "taskCall(", "taskFree(", 'host("session"'),
        "macos/Runner/VideoPreparation.swift": ("taskCall(", "taskFree("),
        "windows/helpers/business/host_core.h": ("phub_task_call", "phub_task_free", '"hostCore"'),
        "windows/helpers/business/account.cpp": ('HostCore("session"', 'HostCore("sessionStep"'),
        android + "HostAuthClient.kt": ('HostCore.call("session"', 'HostCore.call("sessionStep"'),
        "../../sdk/godot/phub.gd": ("PHUB_RIG ", "rig_v3"),
    }.items():
        edges[path] = (*edges.get(path, ()), *names)
    for path in ("lib/host/pages/android_settings.dart", "lib/host/services/business.dart",
                 ANDROID.replace("BusinessChannel.kt", "FlutterSettings.kt"),
                 "macos/Runner/MacBusiness.swift", "ios/Runner/DeviceBusiness.swift",
                 "windows/helpers/business/business.cpp"):
        edges[path] = (*edges.get(path, ()), "selectCompanion", "companionAllowed", "setCompanionAllowed")
    for path in ("lib/main.dart", android + "RigAgentBridge.kt"):
        if any(s in source(path) for s in ("rigServiceMain", "installRigBridge", "FlutterEngine(")):
            raise ValueError(f"Unexpected Rig engine bootstrap in {path}")
    for path, names in edges.items():
        body = source(path)
        for name in names:
            if name not in body:
                raise ValueError(f"Review Rig entry {name} in {path}")
    for path in ("macos/Runner/VideoPreparation.swift", "windows/helpers/business/business.cpp",
                 "android/app/src/main/java/com/mydeepdesign/phub/RigSearch.kt"):
        for field in ("searchAvailable", "searchAddress", "searchEnabled"):
            if f'"{field}"' not in source(path):
                raise ValueError(f"Missing search setting {field} in {path}")
    for path in ("macos/Runner/VideoPreparation.swift", "windows/helpers/business/video_preparation.h",
                 android + "VideoPrepAgent.kt",
                 "../native/rig-runtime/src/coach.rs", android + "HostLiveCoach.kt",
                 "macos/Runner/MacLiveCoach.swift", "windows/helpers/lynx/coach_protocol.h"):
        if '"webContext"' not in source(path):
            raise ValueError(f"Missing search context in {path}")
    for path in ("ios/build-rig.sh", "../native/rig-runtime/agent-dylib.sh"):
        for symbol in ("phub_rig_run", "phub_game_run", "phub_godot_init"):
            if f"-exported_symbol,_{symbol}" not in source(path):
                raise ValueError(f"Missing {symbol} export in {path}")
    for path, legacy in (("ios/Runner/PHOrbitController.mm", "WKWebView"),
                         ("native/godot/PhubGame.gd", "read_buffer_from_stdin"),
                         (android + "RigGameTurn.kt", "RigTurn"),
                         ("native/lynx/PHGameAgent.mm", "PHRunGame("),
                         ("windows/helpers/lynx/pilot.h", "local::RunGame(")):
        if legacy in source(path):
            raise ValueError(f"Legacy game agent dispatch in {path}")
    companion = source(android + "HostGameCompanion.kt")
    if re.search(r"return\s+route\.generate\(", companion):
        raise ValueError("Android companion bypasses Rig")
    for path in (plugin + "BusinessChat.kt",):
        if any(token in source(path) for token in ("RigChatProvider(", "RigTurn {")):
            raise ValueError("Flutter model transport must not start another Android Rig agent")
    obsolete = {"chatContext", "chatModel", "localInference", "history", "chatImage", "chatRecording",
                "allConversations", "restoreConversation", "discardConversation", "conversations", "clear"}
    if obsolete & baseline():
        raise ValueError("Old native role chat handlers on Android")
    for path in HANDLERS.values():
        if obsolete & handlers(path):
            raise ValueError(f"Old native role turn in {path}")
        if not {"roleData", "modelAccess", "speakText"} <= handlers(path):
            raise ValueError(f"Missing Flutter role chat contract in {path}")
    if "local::RunHosted(" in source(HANDLERS["Windows"]):
        raise ValueError("Windows chat must not start a second Rig turn")
    if "RigSearch." in source("ios/Runner/RuntimeHost.swift"):
        raise ValueError("NativeSmoke cannot depend on the business search implementation")
    for path in (HANDLERS["macOS"], HANDLERS["iOS"]):
        if "gameBackground = RigSearch.game" not in source(path):
            raise ValueError(f"Missing game search integration in {path}")
    print("Rig chat, game, voice, search, preparation and watch source references")


def benchmark_contract():
    android = source("../debug-verifier-overlay/LocalEngine.kt")
    prompt = re.search(r'val question = HostChatMessagePayload\("user", "([^"]+)"\)', android).group(1)
    benchmark = source("../native/rig-runtime/benchmark.h")
    speed = source("../native/rig-runtime/model_speed.h")
    if (prompt not in benchmark or "limit = 64" not in android or "count < 64" not in benchmark
            or "(count - 1) * 1e9 / decodeNs" not in speed or "(count - 1) * 1e9 / decodeNs" not in android):
        raise ValueError("Review local timing against Android")
    for path, calls in {
        "../native/rig-runtime/mac-chat.mm": ('@"benchmark"', "phub::benchmark("),
        "ios/Runner/PHRig.mm": ("PHBenchmark(", "phub::benchmark("),
        "ios/build-rig.sh": ("-exported_symbol,_PHBenchmark",),
        "macos/Runner/MacRig.swift": ("PHBenchmark(", '"mode":"benchmark"', "weight.digest"),
        "windows/helpers/business/storage.cpp": ("BenchmarkVerified(", "return benchmark("),
        HANDLERS["Windows"]: ("local::BenchmarkVerified", '"workingOn"', "CancelBenchmark()"),
        HANDLERS["macOS"]: ("benchmark.settings(", "benchmark.cancel()"),
        HANDLERS["iOS"]: ("benchmark.settings(", "benchmark.cancel()", "store.selectLocalModel(",
                          'selectedLocal: String?', 'weight?.id'),
    }.items():
        if any(call not in source(path) for call in calls):
            raise ValueError(f"Missing benchmark adapter in {path}")
    print("Local benchmark prompt, token limit, rate and platform references")


def weight_download():
    subprocess.run([sys.executable, ROOT / "native/voice/weight_manifest.py", "--check"], check=True)
    for path in ("native/voice/VoiceModels.swift", HANDLERS["Windows"]):
        for token in ('"modelCatalog"', '"visionBytes"', "phub_weight_install(", "phub_weight_cancel(",
                      "phub_weight_start_bundle(", '"refresh"', '"delete"'):
            if token not in source(path):
                raise ValueError(f"Missing {token} in {path}")
    for path in (HANDLERS["iOS"], HANDLERS["macOS"]):
        if "ModelDownload.settings(" not in source(path):
            raise ValueError(f"Model download not wired in {path}")
    for path, tokens in {
        "macos/Runner/MacRig.swift": ("selectedWeight()?.file", "selectedWeight()?.vision?.file"),
        "ios/Runner/DeviceBusiness.swift": ("weight: weight, vision: PHHasVision()", "weight?.vision?.file"),
        "native/lynx/PHGameAgent.mm": ("phub::catalog::Builtin()", "gameModel(key,installed,bundled)"),
        "windows/helpers/lynx/pilot.h": ("local::SelectedWeight(",),
        "windows/helpers/business/storage.cpp": ("Verify(path, cancelled, index)", "Verify(projector, cancelled, extra)"),
        "macos/Runner/VideoPreparation.swift": ("phub-companion-v1.json", "phub_weight_catalog("),
        "windows/helpers/business/account.cpp": ("phub-companion-v1.json", "phub_weight_catalog("),
        "../native/rig-runtime/apple-model.h": ("phub::applyTemplate(",),
        "windows/helpers/business/turn.cpp": ("applyTemplate(",),
        "../native/rig-runtime/llama_api.h": ("phub::sampler(", "mode, choices"),
    }.items():
        if any(token not in source(path) for token in tokens):
            raise ValueError(f"Review model selection and updates in {path}")
    print("Model and projector pins match Android, chat and game adapters reference catalog")


def video_contract():
    failed = False
    shared = video_actions()
    commands = {"events", "command", "watch", "close"}
    if not commands | {"prepare", "playPrepared", "cancelPrep", "deletePrep", "redo", "import",
                       "uninstall", "open", "analyze", "cancel", "preview", "listTracks", "removeTrack"} <= shared:
        raise ValueError("Review Android video action dispatch")
    for platform, path in (("Apple", "macos/Runner/AppleVideos.swift"),
                           ("Windows", "windows/helpers/business/videos.h")):
        text = source(path)
        missing = {name for name in shared if f'"{name}"' not in text}
        if platform == "Windows":
            # Business dispatch handles the native file picker and removal.
            business = source(HANDLERS["Windows"])
            wire = source("windows/helpers/business/video_wire.h")
            missing -= commands
            missing |= {name for name in commands
                        if f'action=="{name}"' not in business or f'action=="{name}"' not in wire}
            missing -= {name for name in ("import", "uninstall")
                        if f'action=="{name}"' in business and "videos.Install(" in business
                        and "videos.Uninstall(" in business}
            # Transfer commands are delegated to the page-owned download queue.
            transfer = source("windows/helpers/video_record.h")
            missing -= {name for name in ("pause", "resume") if f'"{name}"' in transfer}
        print(f"{platform} video actions {len(shared)-len(missing)}/{len(shared)}", *sorted(missing))
        failed |= bool(missing)
    return failed


def main():
    benchmark_contract()
    weight_download()
    rig_contract()
    playback_contract()
    model_read()
    demo_contract()
    audio_layout()
    service_exports()
    expected = baseline()
    for path in (ANDROID, "lib/host/services/business.dart"):
        if "phub/market-browser/v1" not in source(path):
            raise ValueError(f"Missing scoped platform browser in {path}")
    if expected.intersection({"webMarket","localApps.pick","startRecording","finishRecording","cancelRecording","recordingLevel"}):
        raise ValueError("Platform operations leaked back into the business channel")
    failed = False
    for path in (ANDROID, "lib/host/services/business.dart", HANDLERS["macOS"],
                 "ios/Runner/AppDelegate.swift", HANDLERS["Windows"]):
        if CHANNEL not in source(path):
            print(f"{path} missing {CHANNEL}", file=sys.stderr)
            failed = True
    for platform, path in HANDLERS.items():
        missing = expected - handlers(path)
        print(f"{platform} {len(expected) - len(missing)}/{len(expected)}", *sorted(missing))
        failed |= bool(missing)
    failed |= video_contract()
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
