"""检查 Java 开源版发布 JAR 与前端源码边界：确认无授权/巡检/在线光猫适配残留（统计上报允许保留）。"""
import io
import hashlib
import json
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FORBIDDEN_TOKENS = (
    b"pilotacs.cn",
    b"version/policy",
    b"TelemetrySync",
    b"i-ddns.com",
    b"hiwyz.com",
    b"hiwyz.cn",
)
FORBIDDEN_CLASS_PREFIXES = (
    "BOOT-INF/classes/com/PilotACS/license/",
    "BOOT-INF/classes/com/PilotACS/common/crypto/",
)


def scan_archive(blob, prefix, findings, class_findings, counts):
    with zipfile.ZipFile(io.BytesIO(blob)) as archive:
        for item in archive.infolist():
            if item.is_dir():
                continue
            data = archive.read(item)
            name = prefix + "!" + item.filename
            counts["entries"] += 1
            if item.filename.endswith(".class"):
                counts["classes"] += 1
            for bad_prefix in FORBIDDEN_CLASS_PREFIXES:
                if item.filename.startswith(bad_prefix):
                    class_findings.append({"entry": name, "prefix": bad_prefix})
            for token in FORBIDDEN_TOKENS:
                hits = data.lower().count(token.lower()) + item.filename.lower().encode().count(token.lower())
                if hits:
                    findings.append({"entry": name, "token": token.decode(), "hits": hits})
            if item.filename.endswith(".jar"):
                scan_archive(data, name, findings, class_findings, counts)


def main():
    jar = ROOT / "target" / "PilotACS-server.jar"
    findings = []
    class_findings = []
    counts = {"entries": 0, "classes": 0}
    scan_archive(jar.read_bytes(), jar.name, findings, class_findings, counts)
    config = ROOT / "target" / "application.yml"
    if config.exists():
        for token in FORBIDDEN_TOKENS:
            hits = config.read_bytes().lower().count(token.lower())
            if hits:
                findings.append({"entry": str(config), "token": token.decode(), "hits": hits})
    frontend = ROOT / "web" / "src"
    fe_findings = []
    for file in frontend.rglob("*"):
        if file.is_file():
            text = file.read_bytes()
            for token in ("views/group", "OltGroupTree", "api/acl", "api/group", "ChinaMap",
                          "views/system/license", "api/license", "/adaptation/test", "/adaptation/save",
                          "/models/capability-options"):
                if token.encode("ascii") in text:
                    fe_findings.append({"file": str(file.relative_to(ROOT)), "token": token})
    for relative in ("views/group", "components/OltGroupTree.vue", "api/acl.js", "api/group.js",
                     "views/system/license.vue", "api/license.js"):
        if (frontend / relative).exists():
            fe_findings.append({"file": str((frontend / relative).relative_to(ROOT)), "token": "exists"})
    passed = not findings and not class_findings and not fe_findings
    report = {
        "edition": "java-opensource",
        "jar": str(jar),
        "bytes": jar.stat().st_size,
        "sha256": hashlib.sha256(jar.read_bytes()).hexdigest(),
        **counts,
        "token_hits": {t.decode(): sum(f["hits"] for f in findings if f["token"] == t.decode()) for t in FORBIDDEN_TOKENS},
        "findings": findings,
        "forbidden_class_findings": class_findings,
        "frontend_findings": fe_findings,
        "passed": passed,
    }
    log = ROOT / "logs" / "package-audit.json"
    log.parent.mkdir(exist_ok=True)
    log.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print(f"{'OK' if passed else 'FAIL'} package audit -> {log}")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
