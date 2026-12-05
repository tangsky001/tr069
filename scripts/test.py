import os, subprocess, sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOGS = ROOT / "logs"
LOGS.mkdir(parents=True, exist_ok=True)
JDK21 = Path(r"D:\IntelliJ IDEA 2025.3.3\jbr")

def main():
    env = os.environ.copy()
    if JDK21.exists():
        env["JAVA_HOME"] = str(JDK21)
        env["PATH"] = str(JDK21 / "bin") + os.pathsep + env.get("PATH", "")
    log_file = LOGS / "mvn-test.log"
    cmd = ["mvn", "test"] + sys.argv[1:]
    with open(log_file, "w", encoding="utf-8") as lf:
        p = subprocess.run(cmd, cwd=str(ROOT), env=env, stdout=lf, stderr=subprocess.STDOUT, shell=(os.name == "nt"))
    tail = log_file.read_text(encoding="utf-8", errors="replace")[-2500:]
    if p.returncode != 0:
        print(f"FAIL mvn test (exit={p.returncode}), see {log_file}")
        print(tail)
        sys.exit(p.returncode)
    print(f"OK mvn test -> {log_file}")
    for line in tail.splitlines():
        if "Tests run:" in line or "BUILD SUCCESS" in line:
            print(line)

if __name__ == "__main__":
    main()
