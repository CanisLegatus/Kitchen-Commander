#!/usr/bin/env python3
"""Decide signing and publishing from trusted ref and a reviewed version request."""
import json
import os
import re
from pathlib import Path


def plan(ref, event, request_changed, manual_publish, version, code, request):
    if not re.fullmatch(r"\d+\.\d+\.\d+", version) or type(code) is not int or code < 1:
        raise ValueError("Invalid Android version")
    if (set(request) != {"version", "tag", "android_code", "publish"}
            or type(request["publish"]) is not bool
            or type(request["android_code"]) is not int
            or request["version"] != version or request["tag"] != "v" + version
            or request["android_code"] != code):
        raise ValueError("Release request must match gradle.properties exactly")
    tag = "v" + version
    trusted_main = ref == "refs/heads/main" and event in {"push", "workflow_dispatch"}
    tag_push = event == "push" and ref.startswith("refs/tags/v")
    if tag_push and ref != "refs/tags/" + tag:
        raise ValueError("Tag does not match Android version")
    if manual_publish and not (trusted_main and event == "workflow_dispatch" and request["publish"]):
        raise ValueError("Manual publication requires main and publish:true in the release request")
    publish = tag_push or (trusted_main and request["publish"] and (request_changed or manual_publish))
    return {"sign": trusted_main or tag_push, "publish": publish, "version": version, "tag": tag}


def main():
    root = Path(__file__).resolve().parents[1]
    properties = dict(line.split("=", 1) for line in (root / "gradle.properties").read_text().splitlines() if "=" in line)
    request = json.loads((root / "release-request.json").read_text())
    answer = plan(os.environ["GITHUB_REF"], os.environ["GITHUB_EVENT_NAME"],
                  os.environ.get("REQUEST_CHANGED") == "true", os.environ.get("MANUAL_PUBLISH") == "true",
                  properties["kitchenVersionName"], int(properties["kitchenVersionCode"]), request)
    values = {k: str(v).lower() if isinstance(v, bool) else v for k, v in answer.items()}
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as out:
        out.writelines(f"{key}={value}\n" for key, value in values.items())
    print(json.dumps(values))


if __name__ == "__main__":
    main()
