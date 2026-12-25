"""오프라인 번들의 SBOM(SPDX 2.3 JSON)을 표준 출력에 쓴다(operations.md OP-R1).

    python3 -I sbom.py <repo 디렉터리> <stage 디렉터리> <판>

담는 것: 번들 저장소의 RPM 전부(이름·판·라이선스·SHA-256), 우리 jar 묶음의 jar(파일 이름), Go 바이너리의 모듈
(build-bundle.sh가 `go version -m`으로 남긴 stage/go-modules.txt). 패키지 단위 목록이다 — 파일 단위 SPDX는 하지 않는다.
"""

import hashlib
import json
import os
import re
import subprocess
import sys
import uuid
from datetime import datetime, timezone


def spdx_id(text):
    return "SPDXRef-" + re.sub(r"[^A-Za-z0-9.-]", "-", text)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def rpm_packages(repo):
    for name in sorted(os.listdir(repo)):
        if not name.endswith(".rpm"):
            continue
        path = os.path.join(repo, name)
        out = subprocess.run(
            ["rpm", "-qp", "--nosignature", "--qf", "%{NAME}\t%{VERSION}-%{RELEASE}\t%{LICENSE}\t%{URL}", path],
            check=True, capture_output=True, text=True).stdout
        pkg, version, license_text, url = out.split("\t")
        yield {
            "SPDXID": spdx_id("rpm-" + name),
            "name": pkg,
            "versionInfo": version,
            "packageFileName": "repo/" + name,
            "downloadLocation": url if url and url != "(none)" else "NOASSERTION",
            "licenseDeclared": "NOASSERTION",
            "licenseComments": license_text,
            "checksums": [{"algorithm": "SHA256", "checksumValue": sha256(path)}],
            "filesAnalyzed": False,
        }


def jar_packages(stage):
    for part in ("server", "realtime"):
        lib = os.path.join(stage, part, "lib")
        for name in sorted(os.listdir(lib)):
            if name.endswith(".jar"):
                yield {
                    "SPDXID": spdx_id("jar-" + part + "-" + name),
                    "name": name[:-4],
                    "packageFileName": part + "/lib/" + name,
                    "downloadLocation": "NOASSERTION",
                    "licenseDeclared": "NOASSERTION",
                    "checksums": [{"algorithm": "SHA256", "checksumValue": sha256(os.path.join(lib, name))}],
                    "filesAnalyzed": False,
                }


def go_packages(stage):
    path = os.path.join(stage, "go-modules.txt")
    if not os.path.exists(path):
        return
    seen = set()
    with open(path, encoding="utf-8") as f:
        for line in f:
            fields = line.split()
            # `go version -m` 출력: "\tdep\t<모듈>\t<판>\t<해시>"
            if len(fields) >= 3 and fields[0] == "dep" and (fields[1], fields[2]) not in seen:
                seen.add((fields[1], fields[2]))
                yield {
                    "SPDXID": spdx_id("go-" + fields[1] + "-" + fields[2]),
                    "name": fields[1],
                    "versionInfo": fields[2],
                    "downloadLocation": "https://" + fields[1],
                    "licenseDeclared": "NOASSERTION",
                    "filesAnalyzed": False,
                }


def main(argv):
    repo, stage, version = argv[1:4]
    packages = list(rpm_packages(repo)) + list(jar_packages(stage)) + list(go_packages(stage))
    document = {
        "spdxVersion": "SPDX-2.3",
        "dataLicense": "CC0-1.0",
        "SPDXID": "SPDXRef-DOCUMENT",
        "name": "clips-bundle-" + version,
        "documentNamespace": "https://example.invalid/spdx/clips-bundle-" + version + "-" + str(uuid.uuid4()),
        "creationInfo": {
            "created": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "creators": ["Tool: deploy/packaging/rpm/sbom.py"],
        },
        "packages": packages,
    }
    json.dump(document, sys.stdout, indent=2, ensure_ascii=False)
    sys.stdout.write("\n")


if __name__ == "__main__":
    main(sys.argv)
