import os, shutil, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOGS = ROOT / "logs"
LOGS.mkdir(parents=True, exist_ok=True)
JDK21 = Path(r"D:\IntelliJ IDEA 2025.3.3\jbr")

def node_needs_legacy_openssl(env):
    p = subprocess.run(["node", "-v"], env=env, capture_output=True, text=True, shell=(os.name == "nt"))
    if p.returncode != 0:
        return False
    ver = p.stdout.strip().lstrip("v").split(".", 1)[0]
    return ver.isdigit() and int(ver) >= 17

def run(cmd, cwd, log_name):
    env = os.environ.copy()
    if JDK21.exists():
        env["JAVA_HOME"] = str(JDK21)
        env["PATH"] = str(JDK21 / "bin") + os.pathsep + env.get("PATH", "")
    if cmd and cmd[0] == "npm" and "--openssl-legacy-provider" not in env.get("NODE_OPTIONS", ""):
        if node_needs_legacy_openssl(env):
            opts = env.get("NODE_OPTIONS", "").strip()
            env["NODE_OPTIONS"] = (opts + " --openssl-legacy-provider").strip()
    log_file = LOGS / log_name
    shell = (os.name == "nt")
    with open(log_file, "w", encoding="utf-8") as lf:
        p = subprocess.run(cmd, cwd=str(cwd), env=env, stdout=lf, stderr=subprocess.STDOUT, shell=shell)
    if p.returncode != 0:
        print(f"FAIL {cmd} (exit={p.returncode}), see {log_file}")
        print(log_file.read_text(encoding="utf-8", errors="replace")[-2500:])
        sys.exit(p.returncode)
    print(f"OK {cmd} -> {log_file}")

if __name__ == "__main__":
    skip_web = "--skip-web" in sys.argv
    skip_tests = "--skip-tests" in sys.argv
    static_dir = ROOT / "src" / "main" / "resources" / "static"
    if not skip_web and (ROOT / "web" / "package.json").exists():
        if static_dir.exists():
            shutil.rmtree(static_dir)
        run(["npm", "run", "build:prod"], ROOT / "web", "web-build.log")
    elif skip_web and not (static_dir / "index.html").exists():
        print(f"FAIL --skip-web 但前端构建产物缺失: {static_dir / 'index.html'}；前端产物不随源码入库，请先运行一次 python scripts/build.py（需 Node.js）")
        sys.exit(1)
    mvn_cmd = ["mvn", "clean", "package"]
    if skip_tests:
        mvn_cmd.append("-DskipTests")
    run(mvn_cmd, ROOT, "mvn-build.log")

    run([sys.executable, str(ROOT / "scripts" / "audit_package.py")], ROOT, "package-audit.log")
