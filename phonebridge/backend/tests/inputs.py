"""Verify the existing widget integration patch compiles against the pre-install sources."""

import re
import shutil
import subprocess as sp
import sys
import tempfile
from pathlib import Path

root = Path(__file__).resolve().parents[1]
src = Path(sys.argv[1])
patch = root / "widget.patch"
names = re.findall(r"^--- a/(.+)$", patch.read_text(), re.MULTILINE)
with tempfile.TemporaryDirectory() as tmp:
    out = Path(tmp)
    for name in names:
        shutil.copyfile(src / name, out / name)
    sp.run(
        ["patch", "--batch", "--forward", "--silent", "-p1", "-i", patch],
        cwd=out,
        check=True,
    )
    for name in names:
        if name.endswith(".qml"):
            sp.run(
                [
                    "/usr/lib/qt6/qmlcachegen",
                    "--resource-path",
                    "/CallApp/" + name,
                    "-o",
                    out / (name + "c"),
                    out / name,
                ],
                check=True,
            )
        else:
            compile((out / name).read_text(), name, "exec")
    qml_count = sum(name.endswith(".qml") for name in names)
    print(
        f"PASS {qml_count} QML files and {len(names) - qml_count} Python widget files compiled"
    )
