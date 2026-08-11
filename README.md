# 慧医云 HUIYI CLOUD

![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F)
![Vue](https://img.shields.io/badge/Vue-3.4-42B883)
![MySQL](https://img.shields.io/badge/MySQL-8.0-4479A1)
![Redis](https://img.shields.io/badge/Redis-7-DC382D)
![Docker](https://img.shields.io/badge/Docker-Compose-2496ED)
![License](https://img.shields.io/badge/License-MIT-yellow)

> 面向医药供应链与医疗机构的 B 端数字医疗平台。药品从药企铺货、销售、库存预警、补货，到终端查询、临床反馈、供给回流，在系统内形成完整闭环；并内置基于 RAG 的本地知识库 AI 问答助手，以悬浮精灵形式接入全角色工作台。

## ✨ 特性

- **完整供应链闭环**：药品录入 → 铺货 → 销售 → 库存预警 → 补货 → 终端查询 → 临床反馈 → 供给回流，全链路在一个系统内贯通。
- **本地知识库 AI 问答（RAG）**：企业私有资料（政策、材料、公告）可问答、可溯源，回答附 `[1][2]` 来源引用；scope 行级隔离防串读；防幻觉三板斧（相似度门槛 + 拒答检测 + 强制附来源）。
- **高并发防超卖**：`UPDATE ... WHERE stock_qty >= qty` 条件更新 + InnoDB 行锁，把判断下沉到数据库，天然防超卖、无需分布式锁；`@Version` 乐观锁兜底；进销存三值对账。
- **三态滑块验证码**：阿里云验真 + ENABLED / PASS / LOCK 三态运行时热切换，在安全与成本间灰度降级，避免管理员自锁。
- **多角色数据隔离**：DataScopeInterceptor 在 SQL 层统一注入归属过滤，业务侧与 RAG 侧复用同一套 scope 语义。
- **全栈容器化 + 可观测**：`docker compose up -d` 一键起 MySQL + Redis + 后端 + 前端；Actuator + Micrometer + Prometheus + Grafana 指标，Druid 慢 SQL 治理。

## 🧱 技术栈

| 层 | 选型 |
|---|---|
| **前端** | Vue 3.4 · Vite 5 · Element Plus 2.7 · Pinia · Vue Router · Axios · ECharts 5 · 高德地图 JS · marked + DOMPurify |
| **后端** | Spring Boot 3.2.5 · MyBatis-Plus 3.5.7 · JWT（jjwt 0.12）· Flyway · Knife4j · Spring Actuator |
| **数据 / 中间件** | MySQL 8（24 表）· Redis 7 · HikariCP · Micrometer + Prometheus |
| **AI / RAG** | bge-m3 嵌入（SiliconFlow）· Qwen3 / DeepSeek-V3 作答 · MySQL 存档 + 内存余弦检索 · scope 行级隔离 |
| **部署** | Docker Compose · Prometheus + Grafana · Nginx 反代 |

## 🖼 界面预览

| 落地页 | 登录（滑块验证码）|
|---|---|
| ![落地页](docs/screenshots/landing.png) | ![登录](docs/screenshots/login-slide.png) |

| 管理员数据看板 | 知识库 RAG 问答 |
|---|---|
| ![管理看板](docs/screenshots/admin-dashboard.png) | ![RAG 问答](docs/screenshots/rag-chat.png) |

## 🚀 快速开始

### 方式一：Docker 一键启动（推荐）

前置：[Docker](https://www.docker.com/) 与 Docker Compose。

```bash
git clone https://github.com/xuzhili835/huiyiyun.git
cd huiyiyun

cp .env.example .env
# 编辑 .env，至少修改以下项：
#   MYSQL_PASSWORD / MYSQL_ROOT_PASSWORD   数据库密码
#   HUIYI_JWT_SECRET                        JWT 签名密钥（≥ 32 字符）
# 如需启用真实 RAG（默认走本地 stub，不调用付费 API）：
#   HUIYI_KB_EMBEDDING_IMPL=siliconflow
#   HUIYI_KB_CHAT_IMPL=siliconflow
#   HUIYI_KB_SILICONFLOW_API_KEY=sk-xxx

docker compose up -d --build
```

- 前端：http://localhost
- 后端 API：http://localhost:8080
- 接口文档（Knife4j）：http://localhost:8080/doc.html

启动后 Flyway 自动建表并写入种子数据，默认账号见 `backend/src/main/resources/db/migration` 中的种子脚本。

### 方式二：本地开发

后端（JDK 17+、Maven）：

```bash
cd backend
# 本地机密放 application-local.yml（已 gitignore），可从 application-local.yml.example 复制
mvn spring-boot:run
```

前端（Node 18+）：

```bash
cd frontend
npm install
cp .env.example .env.local   # 填 VITE_AMAP_KEY（高德地图，留空则降级占位地图）
npm run dev
```

## 📂 项目结构

```
huiyiyun/
├── backend/                      # Spring Boot 服务
│   ├── src/main/java/com/huiyi/
│   │   ├── modules/              # 业务模块（user / drug / stock / sales / feedback / kb ...）
│   │   └── common/               # 通用：RBAC 拦截、JWT、验证码、Result 包装
│   ├── src/main/resources/
│   │   ├── application.yml       # 主配置（密钥均为 ${ENV} 占位）
│   │   ├── application-local.yml.example   # 本地机密模板
│   │   ├── db/migration/         # Flyway V1–V13 建表 + 种子
│   │   └── mapper/               # MyBatis XML
│   ├── Dockerfile
│   └── pom.xml
├── frontend/                     # Vue 3 SPA
│   ├── src/
│   ├── nginx.conf                # 容器内 nginx，反代 /api/ → backend:8080
│   ├── Dockerfile
│   └── package.json
├── deploy/                       # 部署配置（nginx / prometheus / grafana）+ DOCKER.md
├── docs/screenshots/             # 界面截图
├── docker-compose.yml
├── .env.example                  # 环境变量模板
└── README.md
```

## 🧩 核心模块

| 编号 | 模块 | 要点 |
|---|---|---|
| M1 | 用户与权限 | RBAC · JWT · 滑块 / 图形验证码 |
| M2 | 医师管理 | CRUD · 分配科室 |
| M3 | 医药公司 | 启停 · 政策发布 |
| M4 | 药品与库存 | 上下架 · 低库存预警 |
| M5 | 销售与补货 | 防超卖 · 进销存对账 |
| M6 | 销售网点 | 高德地图选点 |
| M7 | 医疗机构 | 地图 · 分布 |
| M8 | 临床反馈 | 状态机流转 |
| M9 | 数据看板 | ECharts · 角色化 |
| M10 | 基础支撑 | 字典 · 三类审计日志 |
| M11 | 通知中心 | 铃铛轮询 |
| M12 | 系统监控 | Actuator · Druid |
| M13 | 知识库 RAG | bge-m3 · Qwen3 · scope 隔离 |
| M14 | 缓存 | Redis 读穿写删 |

## 👥 角色与权限（4 + 1）

| 角色 | 职责 |
|---|---|
| 系统管理员 | 主数据 · 机构 / 药企启停 · 监控 · 知识库 |
| 医药公司 | 药品库存销售 · 补货 · 网点 · 受理反馈 |
| 医疗机构 | 本院科室医师 · 只看本院反馈 · 公告 |
| 医师 | 提交 / 撤回临床反馈 · 查政策材料 |
| 游客（只读） | 免登录体验 · 敏感字段脱敏 · 2h 短令牌 |

权限机制：RBAC + DataScopeInterceptor 行级隔离 + JWT/Redis 会话 + 写操作归属二次校验 + 游客 `@JsonView` 脱敏 + IP 限流。

## ⚙️ 配置说明

所有密钥通过环境变量（`.env`）注入，不进代码、不进镜像、不进 Git。

| 变量 | 说明 |
|---|---|
| `MYSQL_*` / `REDIS_*` | 数据库 / 缓存连接；改 host 即可切自建或托管实例 |
| `HUIYI_JWT_SECRET` | JWT 签名密钥，生产必改（≥ 32 字符）|
| `HUIYI_KB_*` | 知识库 RAG：`IMPL=hashing/templated` 走本地 stub（不付费），`siliconflow` 走真实嵌入与作答 |
| `HUIYI_ALIYUN_CAPTCHA_*` | 阿里云滑块验证码凭据 |
| `VITE_AMAP_KEY` | 高德地图 Web JS key（前端构建期写入）|

## 📈 监控（可选）

```bash
docker compose --profile monitor up -d
# Grafana: http://localhost:3000 （admin / .env 中 GF_SECURITY_ADMIN_PASSWORD）
```

Prometheus 抓取后端 `/actuator/prometheus`，Grafana 启动时自动导入数据源与概览仪表盘（HTTP 速率 / p95、JVM、Druid 连接池、进程 CPU）。

## 📚 更多文档

- 部署详解与排错：[`deploy/DOCKER.md`](deploy/DOCKER.md)
- 知识库 RAG 设计：[`backend/本地知识库AI问答-设计.md`](backend/本地知识库AI问答-设计.md)
- 数据模型与设计文档：`backend/*.md`

## 📄 License

[MIT License](LICENSE) © 2026 xuzhili835

---

> 本项目为学习 / 课程实践项目，聚焦医药供应链数字化的工程实现，不涉及患者诊疗、电子病历、处方流转与医保结算（规划中的二期方向）。
