"""Run only against a separate, signed test helper (see protocol.md)."""
import os
import selectors
import subprocess
import sys
import time
from pathlib import Path

binary = Path(sys.argv[1]).resolve() / "Contents/MacOS/PHubGodot"
if subprocess.run([binary, "untrusted.pck"]).returncode != 64:
    raise RuntimeError("unexpected app ID accepted")


class Host:
    def __init__(self):
        self.child = subprocess.Popen([binary, "orbit-tap"], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.selector = selectors.DefaultSelector()
        self.selector.register(self.child.stdout, selectors.EVENT_READ)
        self.log = b""

    def send(self, command):
        self.child.stdin.write((command + "\n").encode())
        self.child.stdin.flush()

    def expect(self, marker, count=1, timeout=5):
        deadline = time.monotonic() + timeout
        while self.log.count(("PHUB " + marker + "\n").encode()) < count:
            if not self.selector.select(max(0, deadline - time.monotonic())):
                raise TimeoutError(f"expected {marker} x{count}")
            chunk = os.read(self.child.stdout.fileno(), 4096)
            if not chunk:
                raise RuntimeError(f"closed before {marker}")
            self.log += chunk
            print(self.child.pid, chunk.decode().strip(), flush=True)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        if self.child.poll() is None:
            self.child.terminate()
            self.child.wait(timeout=4)
        self.selector.close()

    def ready(self):
        self.expect("firstScreen", timeout=15)
        self.expect("bridge orbitStatus")
        self.expect("published")
        self.expect("contextReady")
        self.expect("contextUpdated")

    def stop(self, explicit):
        if explicit:
            self.send("close")
        self.child.stdin.close()
        self.expect("contextClosed")
        assert self.child.wait(timeout=4) == 0
        assert b"PHUB error " not in self.log
        assert b"score\":" not in self.log and b"observation" not in self.log


with Host() as first:
    first.ready()
    first.send("focus")
    first.send("pause")
    first.expect("contextPaused")
    first.send("pause")
    first.send("resume")
    first.expect("contextResumed")
    first.expect("contextUpdated", 2)
    assert first.log.count(b"PHUB contextPaused\n") == 1
    first.stop(explicit=False)
with Host() as second:
    second.ready()
    second.stop(explicit=True)
print("Godot singleton, context round trip, pause, resume, EOF, reopen and close passed")

# The second independently launched sample should defocus the first. Do not
# run this opt-in check while other tests are controlling the desktop.
if "--windows" in sys.argv:
    with Host() as a:
        a.ready()
        with Host() as b:
            b.ready()
            a.expect("contextPaused")
            b.stop(explicit=True)
        a.send("focus")
        a.expect("contextResumed")
        a.expect("contextUpdated", 2)
        a.stop(explicit=True)
    print("Godot two real windows: focus loss, focus return and refresh passed")
