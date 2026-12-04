"""Run against compiled Java classes, target/classpath.txt and the built workbench.
Requires JDK 21+, Edge and Node Playwright (installed locally or on NODE_PATH).
"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]


def run(folder, screenshots):
    project = folder / "project"
    project.mkdir()
    environment = dict(os.environ, LIFETWIN_DATA=str(folder / "db"))
    java_home = os.environ.get("LIFETWIN_JAVA_HOME") or os.environ["JAVA_HOME"]
    classpath = os.pathsep.join([str(ROOT / "target/classes"),
                                (ROOT / "target/classpath.txt").read_text().strip()])
    cli = [str(Path(java_home) / "bin/java"), "-cp", classpath, "life.spf.LifeTwin"]
    with subprocess.Popen([*cli, "workbench", project], cwd=ROOT, env=environment,
                          stdout=subprocess.PIPE, text=True) as server:
        try:
            base = server.stdout.readline().strip()
            if not base.startswith("http://127.0.0.1:"):
                raise RuntimeError("Workbench did not print its loopback URL")
            screenshots.mkdir(parents=True, exist_ok=True)
            subprocess.run(["node", ROOT / "workbench/tests/edge.cjs", base, screenshots],
                           cwd=ROOT, check=True, timeout=180)
        finally:
            server.terminate()
            server.wait(timeout=15)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="lifetwin-edge-") as temp:
        folder = Path(temp)
        run(folder, args.screenshots.resolve() if args.screenshots else folder / "screenshots")
