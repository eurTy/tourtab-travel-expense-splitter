"""Rebuild Android accounting classes and run synthetic JVM tests without a device."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


HERE = Path(__file__).resolve().parent
JSON_SHA = "dfb7bae2f404cfe0b72b4d23944698cb716b7665171812a0a4d0f5926c0fac79"
ZXING_SHA = "71de5d89341b5fcf5dd89da7f44e84d825d0e084cdf3ec77c9abe26b0f0ceb13"


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def jar(path, digest):
    path = path.resolve()
    check(path.is_file() and hashlib.sha256(path.read_bytes()).hexdigest() == digest,
          f"Missing or unexpected dependency: {path.name}. See README.md for versions and hashes.")
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", type=Path, default=HERE.parents[1])
    parser.add_argument("--json-jar", type=Path)
    parser.add_argument("--zxing-jar", type=Path)
    parser.add_argument("--output", type=Path, help="New folder for test evidence. Default: a new temporary folder.")
    parser.add_argument("--suite", choices=["current", "baseline", "random"], default="current")
    args = parser.parse_args()
    project = args.project.resolve()
    root = project / "build/android-deps"
    manifest = project / "tests/android/AndroidManifest.xml"
    app = project / "app"
    version = re.search(r'versionName\s*=\s*"([^"]+)"', (app / "build.gradle.kts").read_text("utf-8")).group(1)
    baseline = args.suite == "baseline"
    random_only = args.suite == "random"
    check(not baseline or version == "0.2.17", "Use an original v0.2.17 checkout for --suite baseline.")
    jvm_json = jar(args.json_jar or root / "android-json-0.0.20131108.vaadin1.jar", JSON_SHA)
    zxing = jar(args.zxing_jar or root / "zxing-core-3.5.4.jar", ZXING_SHA)
    suffix = ".exe" if os.name == "nt" else ""
    check(os.getenv("JAVA_HOME") and os.getenv("ANDROID_HOME"), "Set JAVA_HOME and ANDROID_HOME.")
    sdk = Path(os.environ["ANDROID_HOME"]).resolve()
    android = sdk / "platforms/android-36.1/android.jar"
    aapt = sdk / "build-tools/36.1.0" / ("aapt2" + suffix)
    java_bin = Path(os.environ["JAVA_HOME"]).resolve() / "bin"
    javac = java_bin / ("javac" + suffix)
    java = java_bin / ("java" + suffix)
    for f in (manifest, android, aapt, javac, java):
        check(f.is_file(), f"Missing {f.name}. Check project, SDK and JDK.")
    if args.output:
        output = args.output.resolve()
        output.mkdir(parents=True, exist_ok=False)
    else:
        output = Path(tempfile.mkdtemp(prefix="ledger-audit-results-")).resolve()
    print(f"Source version {version}, suite {args.suite}. Output: {output}", flush=True)
    with tempfile.TemporaryDirectory(prefix="ledger-audit-build-") as tmp:
        work = Path(tmp).resolve()
        classes = work / "classes"
        generated = work / "generated"
        probe = work / "probe"
        for folder in (classes, generated, probe):
            folder.mkdir()
        # Relative inputs keep aapt2 compatible with Windows paths containing non-ASCII characters.
        shutil.copytree(app / "src/main/res", work / "res")
        shutil.copyfile(manifest, work / "AndroidManifest.xml")
        subprocess.run([aapt, "compile", "--dir", "res", "-o", "res.zip"], cwd=work, check=True)
        subprocess.run([aapt, "link", "-o", "resources.apk", "-I", android, "--manifest", "AndroidManifest.xml",
                        "--java", "generated", "--custom-package", "com.rideledger", "res.zip"], cwd=work, check=True)
        libraries = [jvm_json, zxing, android]

        def compile_java(sources, dest, deps):
            cp = os.pathsep.join(str(item) for item in deps)
            subprocess.run([javac, "--release", "17", "-encoding", "UTF-8", "-cp", cp, "-d", dest,
                            *sorted(sources)], cwd=work, check=True)

        def run_java(entry, log, *parameters, view=False):
            cp = os.pathsep.join(str(item) for item in (([probe] if view else []) + [classes, *libraries]))
            result = subprocess.run([java, "-Xmx512m", "-Dfile.encoding=UTF-8", "-Duser.timezone=Asia/Shanghai",
                                     "-Duser.language=zh", "-Duser.country=CN", "-cp", cp,
                                     "com.rideledger." + entry, *parameters],
                                    cwd=work, stdout=subprocess.PIPE, check=True)
            (output / log).write_bytes(result.stdout)
            print(result.stdout.decode("utf-8").strip(), flush=True)

        sources = list((app / "src/main/java").rglob("*.java"))
        sources += list(generated.rglob("*.java"))
        if random_only:
            sources.append(HERE / "src/LedgerAudit.java")
        else:
            mixed = "history/v0.2.17/MixedTrips217.java" if baseline else "src/MixedTrips217.java"
            sources += [HERE / "src/LedgerAudit217.java", HERE / mixed]
            if not baseline:
                sources += [HERE / "src/FixedFxChecks.java", project / "tests/android/LedgerReportChecks.java"]
        compile_java(sources, classes, libraries)
        compile_java((HERE / "platform").glob("*.java"), classes, libraries)
        if random_only:
            run_java("LedgerAudit", "run.txt")
            def metrics(f):
                line = next(line for line in f.read_text("utf-8").splitlines() if line.startswith("PASS {"))
                return json.loads(line[5:])
            check(metrics(output / "run.txt") == metrics(HERE / "history/v0.2.14/run.txt"),
                  "Unexpected random ledger coverage")
            return
        run_java("LedgerAudit217", "run.txt", output, version)
        if not baseline:
            run_java("FixedFxChecks", "extra.txt")
        compile_java((HERE / "view-probe").glob("*.java"), probe, [classes, *libraries])
        run_java("ReportViewProbe", "report-view.txt", version, "166" if baseline else "0", view=True)

        def read(folder, name):
            return json.loads((folder / name).read_bytes())

        reference = HERE / "history" / ("v0.2.17" if baseline else "fixed-0.2.17")
        for name in ("results.json", "rounding-grid.json", "random.json"):
            observed, expected = read(output, name), read(reference, name)
            if name == "results.json":
                for key in ("passed", "failures", "examples"):
                    check(observed[key] == expected[key], f"Unexpected {key} in {name}")
            else:
                check(observed == expected, f"Unexpected metrics in {name}")
        for name in ("personal.csv", "shared.csv", "personal-log.txt", "shared-log.txt"):
            def export_text(path):
                return [line for line in path.read_text("utf-8-sig").splitlines()
                        if not line.startswith("生成时间：")]
            check(export_text(output / name) == export_text(reference / name), f"Unexpected export: {name}")
        print("Confirmed known v0.2.17 failures." if baseline else "Current accounting checks passed.")


if __name__ == "__main__":
    main()
