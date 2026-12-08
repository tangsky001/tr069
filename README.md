# PilotACS

**面向光猫（ONT/ONU）的 CWMP · TR-069 集中管理平台** —— 设备纳管 · 配置下发 · 工单闭环 · OLT 融合

后端 Spring Boot 3.2.5 + Java 21 ｜ 前端 Vue 2.6 + Element UI ｜ 协议层 Netty 自研 ｜ 许可证 Apache-2.0

[English](./README.en.md) | 简体中文

- 仓库地址：[Gitee](https://gitee.com/kangweft/tr069) ｜ [Gitcode](https://gitcode.com/tangsky001/PilotACS) ｜ [GitHub](https://github.com/tangsky001/tr069)（三源同步，按网络就近访问）
- 部署交付：[部署手册](./doc/DEPLOYMENT.md) ｜ [容器化一键部署](./doc/DOCKER.md)
- 适配档案：[已适配光猫型号](./doc/ADAPTED_MODELS.md)
- 二次开发：[后端开发指南](./doc/BACKEND.md) ｜ [故障排查手册](./doc/DEBUGGING.md)
- 工程与界面：[前端工程](./web) ｜ [界面图集](./doc/Display)

---

## 版本与能力

PilotACS 提供**开源版、闭源专业版、闭源运营版**三个发行形态，共用同一套 CWMP 接入层与前端框架，
数据模型、接口契约完全一致——按需选型，可平滑演进。

| 能力 | 开源版 | 闭源专业版 | 闭源运营版 |
| --- | :---: | :---: | :---: |
| 基础接入 | ✓ | ✓ | ✓ |
| 光猫下发 | ✓ | ✓ | ✓ |
| 工单下发 | ✓ | ✓ | ✓ |
| 光猫适配 | ✗ | ✓ | ✓ |
| 电话业务 | ✗ | ✓ | ✓ |
| 远程运维 | ✗ | ✓ | ✓ |
| 装维 APP 接入 | ✗ | ✓ | ✓ |
| 光猫分组 | ✗ | ✗ | ✓ |
| OLT 分组 | ✗ | ✗ | ✓ |
| 电话分组 | ✗ | ✗ | ✓ |
| 分组权限 | ✗ | ✗ | ✓ |
| 分组分机 | ✗ | ✗ | ✓ |
| 多生态高性能实现（C++ 原生 + Java · x86 / ARM） | ✗ | ✓ | ✓ |
| **定位** | 基础能力 · 光猫接入与下发，轻量自建 | 开源版全部能力 + SIP 电话业务 | 专业版全部能力 + 三类分组 |

> 开源版代码即本仓库，可自行部署、改造与共建；闭源专业版、闭源运营版为独立发行版本，
> 不在本仓库提供源码。下文按版本分别展开。

---

## 一、开源版

本仓库公开的是开源版，覆盖**基础接入、光猫下发、工单下发**三项基础能力，并提供 OLT 融合管理与
北向开放接口。光猫适配、电话业务、远程运维、装维 APP 及各类分组能力见后续闭源版本。

### 1. 界面预览

登录：

![登录](doc/Display/170451_518.png)

首页驾驶舱：设备 / 在线 / 离线 / 下发四维统计，光猫品牌分布，工单与模板统计，快速入口：

![首页概览](doc/Display/170528_847.png)

设备列表与业务详情：终端信息、WAN / LAN / WLAN / SIP 业务态、运行信息与批量工具条：

![设备列表](doc/Display/013530_034.png)

![设备详情 - 业务面板](doc/Display/162116_423.png)

工单管理：按 SN/MAC、房间号、业务模板、执行状态检索，支持开通 / 检修工单；按分组选择设备归属属于闭源运营版能力。

超级管理员账密核验：连接请求唤醒设备后逐台现读运营商定制节点，结果按行回显：

![超级管理员账号密码](doc/Display/180849_848.png)

OLT 融合管理：Telnet 实采（华为 MA5683T 实测），采集全程只读，建/删 VLAN、DBA 与线路模板等配置可下发：

![OLT 管理 - 华为面板](doc/Display/164812_931.png)

![OLT 管理 - DBA / 线路模板](doc/Display/164849_972.png)

完整图集见 [doc/Display/](./doc/Display)。

### 2. 已实现能力

| 模块 | 关键实现 |
| --- | --- |
| CWMP 接入 | Inform / 空 POST 探活 / RPC 响应三态链路；Digest 认证（可 `auto` 免认证）；多端口 + 多路径兼容各厂商出厂上报 |
| 会话治理 | 会话状态机、待回应 RPC 队列、超时兜底；周期上报视作心跳，离线仅按长期无通信判定，杜绝误判 |
| 设备纳管与唤醒 | Inform 后下发 `ManagementServer.URL`、`PeriodicInformInterval`、连接请求凭据；人工下发前先发 Connection Request 唤醒终端 |
| 能力模型采集 | 定向采集 WAN / WiFi / LAN / SIP 四类子树，`GetParameterNames` + `GetParameterValues` 分批读值，Inform 触发自动刷新 |
| 意图驱动下发 | 模板入库，下发时由「意图 + 型号映射」在运行时生成真实 CWMP 参数（`template/exec/IntentDeliveryService`） |
| 工单 | 建单、执行留痕、下发前自检，与业务下发共用同一条意图链路 |
| OLT 管理 | 按厂商分发面板（华为 / 中兴 / 烽火 / 鸿升光 / 通用）；真实采集 + 配置下发，表单与命令序列由后端单点生成 |
| 北向开放接口 | 独立端口 `/openapi/v1`，查询 / 下发 / 事件推送三组能力，JWT 鉴权，与管理端物理隔离 |
| 在线更新 | 检查更新 / 多线程下载 / 手动上传 JAR / 确认升级并退出 / 取消回滚 |

待实现清单见「仓库与共建」及 [doc/BACKEND.md](./doc/BACKEND.md)。

### 3. 技术栈

| 层 | 选型 |
| --- | --- |
| 后端 | Spring Boot 3.2.5、Java 21、MyBatis-Plus 3.5.7、MySQL Connector/J、SQLite JDBC 3.46.1（模板库）、Spring Data Redis（Lettuce）、Netty 4.1（OLT Telnet）、JJWT 0.12.6、Knife4j 4.5 + springdoc |
| 构建 | git-commit-id-plugin、spring-boot-maven-plugin |
| 前端 | Vue 2.6 + vue-router + Vuex + Element UI 2.13 + axios |
| 存储 | MySQL 8 / MariaDB 10.6+（业务库）、SQLite 单文件模板库、Redis 6+（可选） |

### 4. 快速开始

```bash
# 建库并建表（脚本含 DELIMITER 触发器，请用 mysql 客户端执行整份脚本）
mysql -u root -p -e "CREATE DATABASE tr_acs DEFAULT CHARACTER SET utf8mb4;"
mysql -u root -p tr_acs < sql/schema.sql

# 启动后端（8888），按需修改 src/main/resources/application.yml
mvn spring-boot:run

# 启动前端（9528，代理 /dev-api → 8888/api）
cd web
npm install --legacy-peer-deps
npm run dev
```

访问 `http://127.0.0.1:9528`。首次启动在 `sys_user` 为空时自动创建初始管理员 **admin / admin**，
**登录后请立即重置密码**。

构建校验：`mvn -q compile`（后端）、`cd web && npx vue-cli-service lint --no-fix`（前端）。

接口文档随服务自动发布：

```
http://127.0.0.1:8888/doc.html           Knife4j 文档界面
http://127.0.0.1:8888/doc/index.html     Swagger UI
http://127.0.0.1:8888/v3/api-docs        OpenAPI 3.0 规范
```

### 5. 端口规划

| 端口 | 用途 | 配置项 |
| --- | --- | --- |
| 8888 | 管理端页面与 `/api` | `server.port` |
| 8899 | 北向接口 `/openapi/v1/**`，与管理端隔离 | `acs.openapi.port` |
| 9090 / 8012 / 8080 / 8082 / 8172 / 5481 / 6060 | 光猫上报监听 | `acs.cwmp.listen-ports` |
| 9528 | 前端开发服务器 | `web/vue.config.js` |

### 6. 关键配置

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `acs.cwmp.listen-ports` | `9090,8082,6060,8012,8080,8172,5481` | 光猫上报端口组，按厂商出厂端口覆盖 |
| `acs.cwmp.cpe-path` | `/ACS-server/ACS` | 上报主路径 |
| `acs.auth.cpe-to-acs-username/password` | `auto` | 光猫连 ACS 的凭据，上线前必须改为真实值 |
| `acs.auth.acs-to-cpe-username/password` | `itms` | ACS 唤醒光猫的连接请求凭据 |
| `acs.public-host` | `127.0.0.1` | ACS 对外地址，上线前必须改为实际域名或 IP |
| `acs.device.provision.enabled` | `true` | Inform 后自动下发 ACS 地址 / 上报间隔 / 凭据 |
| `acs.device.capability.wakeup-enabled` | `true` | 人工下发前先唤醒设备 |
| `acs.queue.enabled` | `true` | 关闭后退回进程内处理 |
| `acs.olt.command-timeout-ms` | `20000` | OLT 单条命令等待提示符超时 |
| `acs.openapi.port` | `8899` | 北向独立端口，置 0 则挂载至管理端口 |
| `admin.jwt.expire-hours` | `12` | 管理端 token 有效期 |

完整配置见 `src/main/resources/application.yml`。JWT 签名密钥由 `JwtSecretProvider` 从进程工作目录
`target/secret.xml` 加载，首次启动自动生成。

### 7. 工程结构

```
PilotACS/
├── README.md                 本文档（简体中文）
├── README.en.md              English version
├── doc/                      部署 / 后端 / 排障 / 型号文档
│   ├── BACKEND.md
│   ├── DEPLOYMENT.md
│   ├── DOCKER.md
│   ├── DEBUGGING.md
│   ├── ADAPTED_MODELS.md
│   └── Display/              界面截图；ops/ 为运营版截图
├── pom.xml                   后端（Maven）
├── Dockerfile / docker-compose.yml / .env.example
├── scripts/                  一键部署脚本（Linux / macOS / Windows）
├── sql/schema.sql            全库唯一建表脚本
├── src/main/java/com/PilotACS/   后端源码
│   ├── cpe/                  协议接入：netty · soap · session · rpc · redis · store
│   ├── olt/                  OLT 纳管：telnet · vendor（hw / zte / Fiberhome / Hsgq）
│   ├── template/             意图模板：exec 下发引擎 · 型号映射
│   ├── worklist/             工单编排
│   ├── biz/                  业务聚合：设备 · 分组 · 权限
│   └── common/               安全 · 日志 · 运行时 · 统一返回
├── src/main/resources/application.yml
└── web/                      前端工程
```

外部配置目录默认 `./configuration`，相对路径按 jar 所在目录解析；型号能力树置于
`configuration/models/{isp}/{型号标识}.xml`，适配档案存放于 SQLite 模板库 `configuration/tr069_tpl.pack`。

### 8. 北向开放接口

独立端口 **8899**，前缀 `/openapi/v1`。管理端登录取得 token 后，北向请求携带 `X-Token` 或
`Authorization: Bearer`。该端口仅暴露北向路径，其余请求一律 404，实现控制面与集成面物理隔离。

**查询**：`GET /devices`、`GET /devices/{sn}`、`GET /devices/{sn}/online`、
`GET /devices/{sn}/capability/tree`、`GET /devices/{sn}/capability/params`、
`GET /devices/{sn}/business`、`GET /devices/{sn}/deliveries`、`GET /devices/{sn}/work-orders`。

**下发**：`GET /deliveries/meta`、`POST /deliveries`、`GET /deliveries/{id}`、
`GET /deliveries?taskNo=`。下发为异步模型，`PENDING` / `RUNNING` 属正常中间态，
终态为 `SUCCESS` / `FAILED` / `REJECTED`；`source + taskNo` 唯一约束保证幂等重放。

**事件**：`GET /events/types`、`GET|POST /events/subscriptions`、`DELETE /events/subscriptions/{id}`、
`POST /events/test`。事件类型 `device.online`、`device.offline`、`delivery.finished`；
推送头携带 `X-ACS-Event-Id`、`X-ACS-Event-Type`、`X-ACS-Signature`，失败按 30s × 2ⁿ 指数退避重试。

### 9. 仓库与共建

三个仓库同源同步，按网络就近访问：

| 访问 | 地址 |
| --- | --- |
| 国内 | https://gitee.com/kangweft/tr069 |
| 国内 | https://gitcode.com/tangsky001/PilotACS |
| 国外 | https://github.com/tangsky001/tr069 |

欢迎共同开发。当前最需要人手的方向：**OLT 写操作补全、批量运维指令、意图字段扩展、
光猫适配档案回传、各厂商版本的命令回显样本**。三个仓库任一提 Issue / PR 都会被看到；
反馈解析类问题请附**原始文本回显**与**设备型号 + 软件版本**，这是定位问题的必要输入。

> 本项目仅用于管理已获授权的自有或受托运维设备：接入他人网络与设备前请先取得书面授权，
> 并遵守当地法律法规与运营商的管理规定。

<<<<<<< HEAD
## 联系作者

- **QQ**：38912748 

只解答tr069-acs相关问题，其它问题一律不回复
- **QQ群**：22047555

QQ群只负责解答tr069-acs相关问题，其它问题一律不解答
=======
---

## 二、闭源专业版

**定位：开源版全部能力 + SIP 电话业务。** 闭源专业版不在本仓库提供源码，在开源版的
基础接入、光猫下发、工单下发之上，叠加**光猫适配、电话业务、远程运维**三项能力。

### 能力

- **光猫适配**：申报运营商、网口数与速率、SIP 数、WiFi 规格 → 试采集逐项验证能力 ↔ CWMP 参数路径 →
  保存为型号适配档案，接入新型号无需改代码。
- **电话业务 / 软交换**：平台级 SIP 分机台账，支持分机注册、短号互打、呼叫队列、通话记录与实时监控；
  SIP 注册账号按「区号 + 分机号」自动拼接。专业版不按省 / 市 / 区县 / 网点划分分机域，
  分机为平台统一台账；层级分组与分组分机属闭源运营版。
- **远程运维**：远程查看系统版本与 Git 信息、运行环境与数据库状态，配合在线更新完成版本维护闭环。

### 界面预览

机型适配：申报 → 试采集 → 能力对照 → 归档：

![设备管理 - 未适配](doc/Display/171236_574.png)

![机型适配 - 申报](doc/Display/171244_327.png)

![机型适配 - 测试中](doc/Display/171437_294.png)

![机型适配 - 测试通过](doc/Display/172759_926.png)

远程运维：

![运维管理](doc/Display/143916_516.png)

---

## 三、闭源运营版

**定位：专业版全部能力 + 三类分组。** 闭源运营版不在本仓库提供源码，在专业版的光猫适配、
电话业务、远程运维之上，叠加**光猫分组、OLT 分组、电话分组、分组权限、分组分机**，
面向多网点、多角色的分级运营场景。运营版截图全部位于 [`doc/Display/ops/`](./doc/Display/ops)。

### 能力

- **三类分组**：OLT、光猫、电话各自按「资源根组 → 省 → 市 → 区县 → 网点」建树，设备可迁移至任意分组。
- **分组权限**：按用户对分组授予查看 / 操作 / 编辑 / 删除权限，未授权用户既看不到也无法操作该分组下的设备。
- **分组分机**：电话按「资源根组 → 省 → 市 → 区县 → 网点」建立分机域，分机归属电话分组，域内短号互打；
  SIP 注册账号按「区号 + 分机号」自动拼接，呼叫队列、通话记录、实时监控共用同一套分机台账。
- **授权管理**：集中查看光猫 / OLT / 电话授权额度、授权单号、租约到期与在线校验状态。
- **运营审计**：操作日志按模块 / 操作人 / 关键字 / 时间筛选，实时日志将后端日志流推送至页面。
- **资源拓扑（规划中）**：按「OLT 局端 → PON 口 → 光猫 ONT」三层展示链路与业务开通情况，
  归属闭源运营版，当前为规划中占位。

### 界面预览

首页与设备管理：

![运营版 - 首页概览](doc/Display/ops/123221_869.png)

![运营版 - 设备管理](doc/Display/ops/123249_324.png)

工单：

![运营版 - 工单](doc/Display/ops/_123348_429.png)

新增工单 · 按分组选择设备归属：

![运营版 - 工单 · 新增工单](doc/Display/122827_336.png)

设备领域 · 分组与权限：

![运营版 - 设备领域 · 移动光猫](doc/Display/ops/123419_589.png)

![运营版 - 设备领域 · 光猫设备权限](doc/Display/ops/123732_381.png)

![运营版 - 设备领域 · OLT 设备权限](doc/Display/ops/123854_429.png)

OLT 分组 · 按分组筛选 OLT / ONU：

![运营版 - OLT 管理（按分组筛选）](doc/Display/122229_905.png)

电话分组 · 分机域与分机管理：

![运营版 - 电话交换 · 分机管理](doc/Display/ops/123125_135.png)

系统管理 · 授权管理与日志：

![运营版 - 系统管理 · 授权管理](doc/Display/ops/124416_844.png)

![运营版 - 系统管理 · 实时日志](doc/Display/ops/124450_205.png)

![运营版 - 系统管理 · 操作日志](doc/Display/ops/124735_558.png)

资源拓扑（规划中，闭源运营版 · OLT → PON 口 → 光猫）：

![运营版 - 资源拓扑（规划中）](doc/Display/ops/124826_837.png)

---

## 四、闭源版的多生态高性能实现

闭源专业版与闭源运营版提供跨生态的高性能发行形态：在 Java 技术栈之外，同步提供 **C++ 原生实现**，
覆盖 x86_64 / ARM64 架构、容器化与最小化系统部署。各形态共用同一套 CWMP 协议语义、数据模型与接口契约，
业务配置与运维方式保持一致，可按性能目标与部署环境自由选择。

### 生态与工程特性

- **Java 生态**：Spring Boot 3 / Java 21 实现，组件体系完整，适合快速定制与生态集成；开源版即基于此形态。
- **C++ 原生生态**：异步 I/O 与事件驱动模型，配合连接池、会话状态内存驻留与批量 RPC 调度，
  显著降低大规模 CWMP 会话下的线程切换与数据库往返开销。
- **原生二进制交付**：Release 构建输出单文件可执行程序，前端资源在构建期嵌入，不依赖 JVM 运行时；
  启动快、部署单元小，支持 systemd、Docker 及最小化系统部署。
- **多架构适配**：提供 x86_64 与 ARM64（aarch64）原生二进制，覆盖通用服务器、ARM 边缘节点及国产化平台；
  Linux 为主要生产目标，Windows 可用于开发调试。
- **兼容的存储与接口**：复用 MySQL 业务库与 SQLite 模板库，Redis 键空间与 Java 版一致；管理端 `/api`、
  北向 `/openapi/v1` 与装维 APP 隧道协议保持兼容，便于灰度切换与双栈并行。
- **轻量资源占用**：运行时依赖与常驻开销精简，适合单节点集中部署或分支机构边缘部署。

### 适用范围

多生态发行形态（Java / C++）随闭源专业版、闭源运营版一并交付；开源版仅提供 Java 实现。
具体架构选型、部署形态与交付方式按项目约定。

---

## 五、装维 APP（闭源专属）

> **不提供开源版本。** 装维 APP 仅面向闭源专业版、闭源运营版用户交付使用；
> 本仓库不包含 APP 源码，也不向开源版用户提供客户端或隧道接入凭据。

装维 APP 是面向现场工程师的移动端，当前交付 **Android 客户端，iOS 版本开发中**；
经内网穿透隧道回连 ACS，与 Web 管理端共用 `/api` 接口与账号体系，移动端身份在 ACS 侧单独识别。

### 能力

- **登录与权限**：账号口令登录，按角色控制工单处理、设备操作与系统设置的可见范围。
- **现场运维**：设备台账检索、WAN / WLAN / SIP 业务快照；长按快捷菜单执行查询超级管理员、深度恢复出厂、标记并置换光猫。
- **工单闭环**：设备 / 工单 / 模板统计，现场新建工单并回写执行结果。
- **诊断与配置**：现场诊断工具与系统设置，隧道地址集中配置。

### 接入方式

移动端 → `https://<subdomain>.<tunnel-domain>`（服务器侧 443）→ 内网穿透隧道 → ACS 管理端 `/api`。
隧道客户端连接服务器的 7000 端口；隧道域名与接入凭据随闭源版本交付时配置，不在开源版中提供。

### 界面预览

移动端登录：

![移动端 - 登录](doc/Display/215250_790.png)

移动端首页概览：

![移动端 - 首页概览](doc/Display/215604_604.png)

移动端设备管理：

![移动端 - 设备管理](doc/Display/220731_618.png)

移动端设备详情 · WAN 连接：

![移动端 - 设备详情 · WAN 连接](doc/Display/221703_511.png)

移动端设备详情 · WLAN / SIP：

![移动端 - 设备详情 · WLAN / SIP](doc/Display/221726_875.png)

移动端设备运维菜单（查询超管 / 恢复出厂 / 标记置换）：

![移动端 - 设备运维菜单](doc/Display/221938_909.png)

---

## 六、界面图集（按版本与设备领域）

下列截图按版本与设备领域分组展示。

### 开源版

#### OLT / ONT 细节

ONT 配置 / 业务流弹窗（点 SN / 模板列）：

![ONT 配置 / 业务流弹窗](doc/Display/013810_265.png)

ONT 业务流弹窗（点业务流「查看」）：

![ONT 业务流弹窗](doc/Display/004502_731.png)

ONT 硬件能力 / 状态弹窗（点 ONT ID）：

![ONT 硬件能力 / 状态弹窗](doc/Display/013739_612.png)

ONT 详情 / 光信息弹窗：

![ONT 详情 / 光信息弹窗](doc/Display/013803_107.png)

ONT 版本 / 注册历史弹窗：

![ONT 版本 / 注册历史弹窗](doc/Display/013753_883.png)

OLT 机框视图（按 `display board` 槽位绘制）：

![OLT 机框视图](doc/Display/122309_321.png)

OLT 业务 / TR069 / 流量模板（真实采集，只读）：

![OLT 业务 / TR069 / 流量模板 1](doc/Display/165011_460.png)

![OLT 业务 / TR069 / 流量模板 2](doc/Display/165021_956.png)

![OLT 业务 / TR069 / 流量模板 3](doc/Display/165027_868.png)

OLT DBA / 线路模板：

![OLT DBA / 线路模板](doc/Display/183844_270.png)

OLT VLAN（三层接口 / 上行透传 / 二层互通 / 静态路由）：

![OLT VLAN](doc/Display/203941_898.png)

#### 首页 / 设备管理 / 其他

新版首页概览（浅色主题，OLT 与光猫统计、地图在线率）：

![新版首页概览](doc/Display/122136_689.png)

新版设备列表：

![新版设备列表](doc/Display/025159_916.png)

新版设备详情 · WAN / LAN / WLAN / SIP：

![新版设备详情](doc/Display/162046_560.png)

设备后台 · 平台服务器配置：

![设备后台 - 平台服务器配置](doc/Display/013724_056.png)

### 闭源专业版

#### 机型适配结果

设备转为「已适配」：

![设备管理 - 已适配](doc/Display/170658_702.png)

适配完成后的业务状态：

![设备管理 - 适配完成后](doc/Display/174419_542.png)

### 闭源运营版

#### 设备领域 / 分组

OLT 设备（左侧分组树）：

![设备领域 - OLT 设备](doc/Display/122344_609.png)

设备权限（按分组授权查看 / 操作 / 编辑）：

![设备领域 - 设备权限](doc/Display/122443_872.png)

光猫设备：

![设备领域 - 光猫设备](doc/Display/122513_760.png)

新建子分组（内置省 / 市 / 区县快捷选择）：

![设备领域 - 新建子分组](doc/Display/122554_392.png)

光猫分组树：

![设备领域 - 光猫分组树](doc/Display/122708_167.png)

光猫设备权限：

![设备领域 - 光猫设备权限](doc/Display/122730_320.png)

#### 资源拓扑（规划中）

![资源拓扑（规划中）](doc/Display/122325_328.png)
>>>>>>> dev
