#!/usr/bin/env python3
"""Dependency-free, offline Maxent build. Python 3.8+ and JDK 8+ required."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE_DIRS = ("density", "density/backend", "density/tools", "gnu/getopt", "gui/layouts", "com/macfaq/io", "ptolemy/plot", "ptolemy/gui", "ptolemy/util")


def java_tool(name, explicit=None):
    if explicit:
        result = Path(explicit)
        if result.is_file():
            return str(result.resolve())
        raise SystemExit("Tool does not exist: " + str(result))
    suffix = ".exe" if os.name == "nt" else ""
    homes = [os.environ.get("JDK_HOME"), os.environ.get("JAVA_HOME")]
    for home in homes:
        if home and (Path(home) / "bin" / (name + suffix)).is_file():
            return str(Path(home) / "bin" / (name + suffix))
    homes = sorted(str(p) for p in (ROOT / ".tools").glob("*/") if (p / "bin").is_dir())
    # A read-only fallback for the development machine; never changes PATH.
    homes += ["C:/Program Files/JetBrains/PyCharm Community Edition 2024.3.4/jbr"]
    found = shutil.which(name)
    if found:
        return found
    for home in homes:
        if home and (Path(home) / "bin" / (name + suffix)).is_file():
            return str(Path(home) / "bin" / (name + suffix))
    raise SystemExit("Cannot find %s. Pass --%s or set JDK_HOME to a JDK 8+ directory." % (name, name))


def run(command, cwd=ROOT):
    result = subprocess.run([str(x) for x in command], cwd=str(cwd), stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE)
    if result.returncode:
        sys.stderr.buffer.write(result.stdout)
        sys.stderr.buffer.write(result.stderr)
        raise SystemExit("Command failed: " + subprocess.list2cmdline([str(x) for x in command]))
    return result


def compile_sources(javac, sources, destination, classpath=None):
    version = run([javac, "-version"])
    version_text = (version.stdout + version.stderr).decode("utf-8", "replace").strip()
    version_number = re.search(r"javac (\d+)", version_text)
    target = ["-source", "8", "-target", "8"] if version_number and version_number.group(1) == "1" else ["--release", "8"]
    # Use an argument file so Windows command-line length does not limit full builds.
    arguments = target + ["-encoding", "UTF-8", "-g", "-Xlint:-options", "-d", str(destination)]
    if classpath:
        arguments += ["-classpath", str(classpath)]
    arguments += [str(p) for p in sources]
    argfile = destination.parent / (destination.name + ".javac.args")
    argfile.write_text("\n".join('"' + a.replace("\\", "/").replace('"', '\\"') + '"' for a in arguments), encoding="utf-8")
    result = run([javac, "@" + str(argfile)])
    return version_text, result.stderr.decode("utf-8", "replace")


def validate_build_paths(source_root, output):
    if ROOT not in output.parents or output == source_root or source_root in output.parents or output in source_root.parents:
        raise ValueError("--output must be a separate directory inside the workspace, outside and not containing the source tree")
    for name in ("classes", "generated-sources", "test-classes"):
        folder = (output / name).resolve()
        if output not in folder.parents or folder == source_root or folder in source_root.parents:
            raise ValueError("Unsafe cleanup target: " + str(folder))


def build(args):
    source_root = Path(args.source).resolve()
    output = Path(args.output).resolve()
    # Only remove our own isolated build subdirectories, never source trees.
    try:
        validate_build_paths(source_root, output)
    except ValueError as exception:
        raise SystemExit(str(exception))
    output.mkdir(parents=True, exist_ok=True)
    classes = output / "classes"
    generated = output / "generated-sources" / "density"
    for folder in (classes, output / "generated-sources", output / "test-classes"):
        if folder.exists():
            shutil.rmtree(folder)
        folder.mkdir(parents=True)
    generated.mkdir(parents=True, exist_ok=True)
    sources = sorted(p for package in SOURCE_DIRS for p in (source_root / package).glob("*.java"))
    if not sources:
        raise SystemExit("No Java sources found in " + str(source_root))
    javac = java_tool("javac", args.javac)
    java = java_tool("java", args.java)
    repairs = []
    if args.repair_upstream_extractor:
        original = source_root / "density/Extractor.java"
        content = original.read_text(encoding="utf-8")
        replacements = [("final float[][] vals = new float[numBackground][ngrids];", "final double[][] vals = new double[numBackground][ngrids];"),
                        ("float[] vals = new float[ngrids];", "double[] vals = new double[ngrids];"),
                        ("(float[]) vals.clone()", "(double[]) vals.clone()")]
        for before, after in replacements:
            if before not in content:
                raise SystemExit("Extractor repair precondition missing: " + before)
            content = content.replace(before, after)
        repaired = generated / "Extractor.java"
        repaired.write_bytes(content.encode("utf-8"))
        sources = [repaired if p == original else p for p in sources]
        repairs = ["Temporary build overlay aligns background storage with existing Rc.double[]; pristine upstream unchanged.",
                   "Release bytecode evidence: Extractor$Rc.vals [D, Rc constructor (...II[D)V, Extractor$1.val$vals [[D; four background storage substitutions match those descriptors."]
    compiler, diagnostics = compile_sources(javac, sources, classes)
    resources = ROOT / "src/main/resources" if source_root == (ROOT / "src/main/java").resolve() else source_root
    for name in ("parameters.csv", "help.html.pre", "helpExplain.html"):
        shutil.copyfile(resources / "density" / name, classes / "density" / name)
    extra_resources = sorted(resources.rglob("*")) if resources == ROOT / "src/main/resources" else sorted((source_root / "gnu/getopt").glob("*.properties"))
    for resource in extra_resources:
        if resource.is_file():
            target_resource = classes / resource.relative_to(resources)
            target_resource.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(resource, target_resource)
    generated_params = run([java, "-Djava.awt.headless=true", "-cp", classes, "density.ParamsPre", "typesafe"]).stdout.replace(b"\r\n", b"\n")
    params_file = generated / "Params.java"
    params_file.write_bytes(generated_params)
    final_sources = [p for p in sources if p != source_root / "density/Params.java"] + [params_file]
    compiler, diagnostics = compile_sources(javac, final_sources, classes)
    help_body = run([java, "-Djava.awt.headless=true", "-cp", classes, "density.Params", "write"]).stdout.replace(b"\r\n", b"\n")
    help_prefix = (classes / "density/help.html.pre").read_bytes().replace(b"\r\n", b"\n")
    (classes / "density/help.html").write_bytes(help_prefix + help_body + b"</blockquote><br></body></html>\n")
    (classes / "density/help.html.pre").unlink()
    license_dir = classes / "META-INF/licenses"
    license_dir.mkdir(parents=True)
    for name in ("LICENSE.md", "license-summary.txt", "license-3rd-party.txt"):
        shutil.copyfile(ROOT / name, license_dir / name)
    manifest = ("Manifest-Version: 1.0\r\nMain-Class: " + args.main_class + "\r\n\r\n").encode("ascii")
    jar = output / "maxent.jar"
    with zipfile.ZipFile(jar, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        entries = {"META-INF/MANIFEST.MF": manifest}
        entries.update((p.relative_to(classes).as_posix(), p.read_bytes()) for p in classes.rglob("*") if p.is_file())
        for name, data in sorted(entries.items()):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            archive.writestr(info, data, compresslevel=9)
    tests = sorted((ROOT / "src/test/java").rglob("*.java")) if args.tests else []
    test_results = []
    if tests:
        compile_sources(javac, tests, output / "test-classes", jar)
        for test in args.tests:
            result = run([java, "-Djava.awt.headless=true", "-cp", str(jar) + os.pathsep + str(output / "test-classes"), test])
            message = result.stdout.decode("utf-8", "replace").strip()
            print(message)
            test_results.append({"class": test, "output": message})
    runtime = run([java, "-version"])
    report = {"source_root": str(source_root), "source_count": len(sources), "compiler": compiler,
              "javac": javac, "java": java, "runtime": (runtime.stdout + runtime.stderr).decode("utf-8", "replace").strip(),
              "target_class_version": 52, "jar": str(jar), "sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
              "generated_params_sha256": hashlib.sha256(generated_params).hexdigest(), "tests": test_results,
              "compiler_diagnostics": diagnostics, "build_repairs": repairs}
    report["source_sha256"] = {str(p.relative_to(source_root)) if source_root in p.parents else "generated/" + p.name:
                                hashlib.sha256(p.read_bytes()).hexdigest() for p in sources}
    if args.artifact:
        artifact = Path(args.artifact).resolve()
        if ROOT not in artifact.parents:
            raise SystemExit("--artifact must be inside the workspace")
        artifact.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(jar, artifact)
        report["artifact"] = str(artifact)
    (output / "build-report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("Built %s (%d source files, Java 8 target), SHA-256 %s" % (jar, len(sources), report["sha256"]))
    return jar


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", default=str(ROOT / "src/main/java"))
    parser.add_argument("--output", default=str(ROOT / "build/optimized"))
    parser.add_argument("--javac")
    parser.add_argument("--java")
    parser.add_argument("--main-class", default="density.MaxEnt")
    parser.add_argument("--tests", nargs="*", default=[])
    parser.add_argument("--artifact", help="Also copy the reproducible JAR to this delivery path")
    parser.add_argument("--repair-upstream-extractor", action="store_true", help="Documented build-only repair for the upstream Extractor array type mismatch")
    build(parser.parse_args())
