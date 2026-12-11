---
name: gitee-tr069-build
description: How to build, test, push, and release gitee_tr069: local commands, which checks must pass before pushing, where CI is, where it releases to, how to roll back. Read this skill first whenever you build, run tests, push, release, or look into why CI is red (for the general approach see kh-start's shipping and gate-red playbooks).
---

# gitee_tr069 build and release

> Skeleton generated at initialization. Commands were detected from build files and package.json; run them once to confirm, then remove the [CONFIRM] marks.

## Local commands

```bash
mvn -q -DskipTests package   # Backend build
mvn test                     # Backend test
mvn spring-boot:run          # Backend run
cd web && npm run dev        # Frontend dev (web)
cd web && npm run preview    # Frontend preview (web)
cd web && npm run lint       # Frontend lint (web)
```

Before pushing:

```bash
python scripts/check-lint.py --ci
```

## CI

- No CI exists yet; check-lint is not wired into CI. The gate is the local `python scripts/check-lint.py --ci` before every push.

## Release

- [CONFIRM] Not filled in yet: write it down the first time a release is made, following kh-start shipping.

## Pitfalls already hit [CONFIRM]

- For each: the symptom, the cause, and how to avoid it now. Anything that can become a check goes to `kh-rule`.
