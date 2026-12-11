---
name: gitee-tr069-backend
description: How to write the gitee_tr069 backend (Java / Spring Boot): where modules and packages go, class suffixes, layering, how to write the persistence layer, migrations, build commands. Read this skill first whenever you create or change a backend class, API, table, mapper, or migration, or when a backend gate is red.
---

# gitee_tr069 backend

> Skeleton generated at initialization. "Detected" below is fact counted from the code; items marked [CONFIRM] are for the owner to decide. Any decided rule a machine can check goes to `kh-rule` to become a check.

## Detected

- Build: maven; Java 21; modules: .
- Source roots: `src/main/java`
- Base package: `com.PilotACS`; 258 production classes, 19 test classes
- Persistence: MyBatis-Plus, MyBatis; 0 mapper XML files (none)
- Migrations: not detected
- Existing gates: not detected
- Largest packages: com.PilotACS.olt.model (69), com.PilotACS.cpe.service (15), com.PilotACS.olt.service (9), com.PilotACS.conf (8), com.PilotACS.cpe.redis (8)

Last package segment and class suffixes (most common first):

| Package segment | Classes | Common suffixes |
|---|---|---|
| `model` | 83 | Request×24, Form×6, Profile×5, Result×5, Info×4 |
| `service` | 38 | Service×26, Resolver×1, Paths×1, Detector×1, Catalog×1 |
| `entity` | 20 | Template×3, Config×3, Record×3, Log×2, Execution×1 |
| `mapper` | 19 | Mapper×19 |
| `controller` | 12 | Controller×12 |
| `config` | 9 | Initializer×5, Config×2, Seeder×1, Properties×1 |
| `conf` | 8 | Config×6, Checker×1, Initializer×1 |
| `redis` | 8 | Cache×2, Config×1, Keys×1, Lifecycle×1, Queue×1 |
| `security` | 7 | Util×2, Interceptor×1, User×1, Permission×1, Service×1 |
| `telnet` | 7 | Charset×1, Session×1, Parser×1, Snapshot×1, Exception×1 |
| `ws` | 6 | Interceptor×3, Handler×2, Appender×1 |
| `dto` | 5 | LoginDTO×1, View×1, RoleCreateDTO×1, UserCreateDTO×1, UserUpdateDTO×1 |
| `report` | 4 | Info×1, Fingerprint×1, Encryptor×1, Task×1 |
| `util` | 3 | Util×1, Utils×1, Crypto×1 |
| `cloud` | 3 | Controller×1, Parser×1, Service×1 |

## Conventions verified by subagent

- Added by subagent: Same layout as the ops edition: feature packages (cpe, worklist, template, biz, olt) with controller/service/mapper/entity inside, plus top-level controller/service/mapper for system features (source: ls src/main/java/com/PilotACS)
- Added by subagent: MySQL tables use MyBatis-Plus BaseMapper, no mapper XML (source: facts.json persistence, mapper_xml=0)
- Added by subagent: CWMP session and WAN orchestration concentrate in cpe/server/CwmpService.java and template/exec/IntentDeliveryService.java (source: facts.json history.repeat_files)
- Added by subagent: Many fixes land here and in gitee_javaitms with the same subject on the same day (source: git log 12-08..12-09 vs gitee_javaitms)

## Placement and naming

- Same layout as the ops edition: package by feature (cpe, worklist, template, biz, olt), then controller / service / mapper / entity inside.
- Follow the newest code; fix old-style names only when you touch them.
- Forbidden patterns: none for now.

## Layering and dependencies [CONFIRM]

- Who may call whom; whether a controller may access the persistence layer directly.
- Which layer owns transactions.

## Domain states

- Use the enum that owns the persisted business state. Do not declare local status codes or aliases in services. If the enum is missing, define it in the project's domain or shared enum package and convert to its storage code only at the boundary. Equal codes from different fields do not imply equal states.

## Persistence

- New code uses MyBatis-Plus. Single-table CRUD is written in code, not XML; XML only for queries MyBatis-Plus cannot express.

## Migrations [CONFIRM]

- Where migration files go and how they are numbered; released migrations are append-only.

## Build

```bash
mvn -q -DskipTests package      # build
mvn test       # test
mvn spring-boot:run        # run locally
```
