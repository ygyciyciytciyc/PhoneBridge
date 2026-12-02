"""Measure the live companion's idle process and its read-only local status command."""

import hashlib
import json
import math
import os
import socket
import statistics
import subprocess
import time
from pathlib import Path


def main():
    unit = "phonebridge.service"
    pid = int(
        subprocess.check_output(
            ["systemctl", "--user", "show", unit, "--property=MainPID", "--value"],
            text=True,
        )
    )
    process = Path("/proc") / str(pid)
    release = (process / "exe").resolve()
    project_binary = Path(__file__).resolve().parents[1] / "build/cachyos-companiond"
    with release.open("rb") as binary:
        deployed_hash = hashlib.file_digest(binary, "sha256").hexdigest()
    with project_binary.open("rb") as binary:
        assert hashlib.file_digest(binary, "sha256").hexdigest() == deployed_hash

    def ticks():
        # /proc/PID/stat has a parenthesized comm field before the numbered fields.
        fields = (process / "stat").read_text().rsplit(")", 1)[1].split()
        return int(fields[11]) + int(fields[12])

    before = ticks()
    start = time.monotonic()
    time.sleep(8)
    sample_duration = time.monotonic() - start
    cpu_percent = (
        (ticks() - before) * 100 / (os.sysconf("SC_CLK_TCK") * sample_duration)
    )
    kib = next(
        int(line.split()[1])
        for line in (process / "status").read_text().splitlines()
        if line.startswith("VmRSS:")
    )

    samples = []
    ipc = Path(os.environ["XDG_RUNTIME_DIR"]) / "phonebridge/control.sock"
    for _ in range(50):
        start = time.perf_counter_ns()
        with socket.socket(socket.AF_UNIX) as connection:
            connection.settimeout(2)
            connection.connect(str(ipc))
            connection.sendall(b'{"op":"status"}\n')
            with connection.makefile("rb") as stream:
                status = json.loads(stream.readline())
        samples.append((time.perf_counter_ns() - start) / 1e6)
        assert status["backend"] == "cachyos-companiond" and status["activeCalls"] == 0
    p95 = sorted(samples)[math.ceil(len(samples) * 0.95) - 1]
    result = {
        "installedBinary": str(release),
        "sha256": deployed_hash,
        "matchesBuild": True,
        "idleSeconds": round(sample_duration, 2),
        "idleCpuPercentOfOneCore": round(cpu_percent, 2),
        "rssMiB": round(kib / 1024, 1),
        "statusSamples": len(samples),
        "ipcMedianMs": round(statistics.median(samples), 3),
        "ipcP95Ms": round(p95, 3),
    }
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
