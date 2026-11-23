#!/usr/bin/env python3
"""Run a real tiny model-import/multi-scenario binary projection through JSON CLI."""
import argparse
import json
from pathlib import Path
import subprocess
import uuid
from build import ROOT, java_tool


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", default=str(ROOT / "build/maxent-backend.jar"))
    parser.add_argument("--java")
    args = parser.parse_args()
    jar = Path(args.jar).resolve()
    if not jar.is_file():
        raise SystemExit("Build maxent-backend.jar first; see docs/backend-api.zh-CN.md")
    output = ROOT / "build" / ("backend-demo-" + uuid.uuid4().hex[:10])
    output.mkdir()
    java = java_tool("java", args.java)

    def call(command, request):
        file = output / (command + ".json")
        file.write_text(json.dumps(request, indent=2) + "\n", encoding="utf-8")
        run = subprocess.run([java, "-Xmx256m", "-Djava.awt.headless=true", "-jar", str(jar), command, str(file)],
                             cwd=str(ROOT), capture_output=True, text=True, encoding="utf-8")
        (output / (command + ".stdout.json")).write_text(run.stdout, encoding="utf-8")
        (output / (command + ".stderr.log")).write_text(run.stderr, encoding="utf-8")
        response = json.loads(run.stdout)
        if run.returncode or not response.get("ok"):
            raise SystemExit(json.dumps(response, ensure_ascii=False))
        return response["result"]

    model = output / "model"
    call("model-import", {"lambdas": str(ROOT / "src/test/resources/models/inference-benchmark.lambdas"),
                          "outputDirectory": str(model), "metadata": {"purpose": "repository demo"}})
    layers = {name: str(ROOT / "analysis/fixtures/layers" / (name + ".asc")) for name in ("v1", "v2")}
    result = call("project", {"schemaVersion": 1, "model": str(model), "outputDirectory": str(output / "job"),
                              "blockRows": 3, "options": {"outputformat": "cloglog"},
                              "scenarios": [{"id": "current", "layers": layers}, {"id": "same-data-second-scenario", "layers": layers}],
                              "products": [{"id": "binary", "kind": "binary", "format": "mxe", "threshold": 0.4,
                                            "thresholdScale": "cloglog"}]})
    print(json.dumps({"outputDirectory": str(output), "result": result}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
