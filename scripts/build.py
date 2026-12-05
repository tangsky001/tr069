import os, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOGS = ROOT / "logs"
LOGS.mkdir(parents=True, exist_ok=True)
JDK21 = Path(r"D:\IntelliJ IDEA 2025.3.3\jbr")

def run(cmd, cwd, log_name):
    env = os.environ.copy()
    if JDK21.exists():
        env["JAVA_HOME"] = str(JDK21)
        env["PATH"] = str(JDK21 / "bin") + os.pathsep + env.get("PATH", "")
    if cmd and cmd[0] == "npm":
        env.setdefault("NODE_OPTIONS", "--openssl-legacy-provider")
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
    if not skip_web and (ROOT / "web" / "package.json").exists():
        run(["npm", "run", "build:prod"], ROOT / "web", "web-build.log")
    mvn_cmd = ["mvn", "clean", "package"]
    if skip_tests:
        mvn_cmd.append("-DskipTests")
    run(mvn_cmd, ROOT, "mvn-build.log")

    run([sys.executable, str(ROOT / "scripts" / "audit_package.py")], ROOT, "package-audit.log")
