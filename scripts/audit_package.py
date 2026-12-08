"""检查 Java 开源版发布 JAR 与前端源码边界：确认无授权/巡检/分组/本地光猫适配残留。

开源版必须经内置 CenterEndpoint 从云端下载已审核机型参数树，因此统计上报与云端机型库下载/目录接口
（/api/statistics/ping、/api/model-lib/download、/api/model-lib/catalog）属于允许保留项，只做命中统计不判违规。
"""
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
    # 本地光猫适配提交入口（开源版只允许云端下载，不允许本地适配/上报）
    b"/adaptation/test",
    b"/adaptation/save",
    b"/models/capability-options",
    b"/api/model-lib/report",
)
FORBIDDEN_CLASS_PREFIXES = (
    "BOOT-INF/classes/com/PilotACS/license/",
    "BOOT-INF/classes/com/PilotACS/common/crypto/",
    "BOOT-INF/classes/com/PilotACS/acl/",
    "BOOT-INF/classes/com/PilotACS/group/",
)
# 允许保留：内置中心地址的统计上报与云端机型库下载接口（仅统计命中，供人工核对）
ALLOWED_CENTER_TOKENS = (
    b"/api/statistics/ping",
    b"/api/model-lib/download",
    b"/api/model-lib/catalog",
)
# 开源版必须具备的云端下载能力
REQUIRED_CLASSES = (
    "BOOT-INF/classes/static/index.html",
    "BOOT-INF/classes/com/PilotACS/common/runtime/CenterEndpoint.class",
    "BOOT-INF/classes/com/PilotACS/cpe/cloud/CloudModelSyncService.class",
    "BOOT-INF/classes/com/PilotACS/cpe/cloud/CloudModelController.class",
    "BOOT-INF/classes/com/PilotACS/cpe/cloud/CloudModelParser.class",
)


def scan_archive(blob, prefix, findings, class_findings, counts, allowed):
    with zipfile.ZipFile(io.BytesIO(blob)) as archive:
        for item in archive.infolist():
            if item.is_dir():
                continue
            data = archive.read(item)
            name = prefix + "!" + item.filename
            counts["entries"] += 1
            for token in ALLOWED_CENTER_TOKENS:
                if token in data:
                    allowed[token.decode()] = allowed.get(token.decode(), 0) + data.count(token)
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
                scan_archive(data, name, findings, class_findings, counts, allowed)


def main():
    jar = ROOT / "target" / "PilotACS-server.jar"
    findings = []
    class_findings = []
    counts = {"entries": 0, "classes": 0}
    allowed = {}
    jar_bytes = jar.read_bytes()
    with zipfile.ZipFile(io.BytesIO(jar_bytes)) as archive:
        missing_required = [name for name in REQUIRED_CLASSES if name not in archive.NameToInfo]
    scan_archive(jar_bytes, jar.name, findings, class_findings, counts, allowed)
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
                          "/models/capability-options", "/api/model-lib/report"):
                if token.encode("ascii") in text:
                    fe_findings.append({"file": str(file.relative_to(ROOT)), "token": token})
    for relative in ("views/group", "components/OltGroupTree.vue", "api/acl.js", "api/group.js",
                     "views/system/license.vue", "api/license.js"):
        if (frontend / relative).exists():
            fe_findings.append({"file": str((frontend / relative).relative_to(ROOT)), "token": "exists"})
    passed = not findings and not class_findings and not fe_findings and not missing_required
    report = {
        "edition": "java-opensource",
        "jar": str(jar),
        "bytes": jar.stat().st_size,
        "sha256": hashlib.sha256(jar_bytes).hexdigest(),
        **counts,
        "token_hits": {t.decode(): sum(f["hits"] for f in findings if f["token"] == t.decode()) for t in FORBIDDEN_TOKENS},
        "findings": findings,
        "forbidden_class_findings": class_findings,
        "frontend_findings": fe_findings,
        "allowed_center_token_hits": allowed,
        "missing_required_classes": missing_required,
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
