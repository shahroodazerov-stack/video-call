"""Run on Linux to exercise the embedded script against a fake powercfg."""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import uuid
from pathlib import Path

if sys.platform != "linux":
    raise SystemExit("This fixture runs only on Linux.")

SCRIPT = (Path(__file__).parents[1] / "windows" / "power.ps1").read_text()
SHELL = shutil.which("pwsh")
if not SHELL:
    raise SystemExit("PowerShell Core (pwsh) is required.")

MOCK = """#!/usr/bin/env python3
import json, os, sys
from pathlib import Path

file = Path(os.environ['LOCALAPPDATA']) / 'fixture'
d = json.loads(file.read_text())
args = sys.argv[1:]
op = args[0]
if op == os.environ['MOCK_FAIL'] and args[3].startswith('5ca83367'):
    sys.exit(1)
if op == '/getactivescheme':
    print('Power Scheme GUID: ' + d['current'] + ' (Example)')
elif op == '/list':
    for key, name in d['schemes'].items():
        print('Power Scheme GUID: ' + key + ' (' + name + ')')
elif op == '/duplicatescheme':
    assert args[1] in d['schemes']
    d['schemes'][args[2]] = 'Copy'
elif op == '/changename':
    d['schemes'][args[1]] = args[2]
elif op == '/setactive':
    assert args[1] in d['schemes']
    d['current'] = args[1]
elif op == '/delete':
    assert args[1] != d['current']
    del d['schemes'][args[1]]
elif op in ('/setacvalueindex','/setdcvalueindex'):
    assert args[1] != d['current']
    d['ops'].append(args)
else:
    sys.exit(3)
file.write_text(json.dumps(d))
"""


def exercise(mode, root):
    mock = root / "System32" / "powercfg.exe"
    mock.parent.mkdir()
    mock.write_text(MOCK)
    mock.chmod(0o700)
    state = root / "fixture"
    default, other = str(uuid.uuid4()), str(uuid.uuid4())
    plans = {default: "Balanced", other: "Custom"}
    values = dict(current=default, schemes=plans, ops=[])
    folder = root / "Payamresan"
    if mode == "stale":
        folder.mkdir()
        old = str(uuid.uuid4())
        values.update(current=old, schemes={**plans, old: "Payamresan Server"})
        (folder / "power.json").write_text(json.dumps(dict(previous=default, clone=old)))
    state.write_text(json.dumps(values))
    owner = subprocess.Popen(["sleep", "40"])
    env = dict(os.environ, LOCALAPPDATA=str(root), SystemRoot=str(root),
               PAYAM_PARENT=str(owner.pid), MOCK_FAIL="/setacvalueindex" if mode == "denied" else "")
    try:
        with subprocess.Popen(
            [SHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", SCRIPT],
            env=env, stdout=subprocess.PIPE, text=True,
        ) as proc:
            line = proc.stdout.readline().strip()
            assert line == ("failed" if mode == "denied" else "active"), line
            if mode != "denied":
                results = json.loads(state.read_text())
                assert len(results["ops"]) == 6
                assert all(v[-1] == "0" for v in results["ops"])
                assert results["current"] != default and len(results["schemes"]) == 3
                if mode == "manual":
                    results["current"] = other
                    state.write_text(json.dumps(results))
                if mode == "killed":
                    owner.kill()
                    owner.wait()
                else:
                    (folder / ("restore-" + str(owner.pid))).touch()
            message = proc.communicate(timeout=15)[0].strip()
            assert message == "restored", message
            final = json.loads(state.read_text())
            assert final["current"] == (other if mode == "manual" else default)
            assert final["schemes"] == plans
            assert not (folder / "power.json").exists()
            print(mode, "passed", flush=True)
    finally:
        owner.terminate()
        owner.wait()


if __name__ == "__main__":
    for scenario in ["restore", "killed", "denied", "manual", "stale"]:
        with tempfile.TemporaryDirectory() as directory:
            exercise(scenario, Path(directory))
