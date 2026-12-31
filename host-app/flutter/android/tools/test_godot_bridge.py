"""Short DEX string fixtures for the Android split APK checks."""
import unittest

from verify_apk import check_godot_bridge


def strings(*names):
    return b"".join(bytes([len(name)]) + name + b"\0" for name in names)


class GodotBridgeTest(unittest.TestCase):
    controls = strings(b"observe_window", b"set_companion_areas", b"open_image_studio",
                       b"agent_context_pull_v1_ready", b"publish")
    rig = strings(b"PHUB_PUBLISH ", b"PHUB_AGENT ", b"PHUB_RIG ", b"rig_v3")

    def test_controls_and_extension_can_be_in_different_dex_files(self):
        check_godot_bridge([self.controls, self.rig], False)

    def test_controls_without_extension_rejected(self):
        with self.assertRaisesRegex(ValueError, "Missing Godot"):
            check_godot_bridge([self.controls], False)

    def test_extra_legacy_entry_or_marker_rejected(self):
        for name in (b"rig_request", b"agent_context", b"agent_context_v1", b"public_state_v2",
                     b"public_actions_v1", b"recent_progress_v1", b"agent_context_pull_v1"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "Retired Godot"):
                check_godot_bridge([self.controls, self.rig, strings(name)], True)

    def test_debug_tools_still_rejected_in_release(self):
        with self.assertRaisesRegex(ValueError, "Unexpected debug tool"):
            check_godot_bridge([self.controls, self.rig,
                                strings(b"Lcom/tiktok/sparkling/debugtool/SparklingDebugTool;")], True)
