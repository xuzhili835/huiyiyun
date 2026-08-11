# 慧医云(HUIYI CLOUD)容器化部署指南

一套 `docker compose up -d` 起全栈:**MySQL + Redis + 后端(Spring Boot)+ 前端(nginx)**,并可选挂 **Prometheus + Grafana** 监控栈。
本文只给操作指导与命令,不在你本机/服务器代为执行。

---

## 0. 拓扑一览

```
huiyiyun-net (bridge)
 ├─ mysql:8.0            卷 mysql_data;启动建库 huiyiyun + 应用用户
 ├─ redis:7-alpine       卷 redis_data;默认无密码(仅内网)
 ├─ backend              JDK22 多阶段构建 → JRE21 跑 jar;depends_on mysql+redis(healthy)
 │                        env: MYSQL_*/REDIS_*/HUIYI_* 全部由 .env 注入
 ├─ frontend (nginx)     node 构建 dist → nginx 托管;/api/ 反代 http://backend:8080
 └─ [profile=monitor]
    ├─ prometheus        抓 backend:8080/actuator/prometheus(+node-exporter:9100)
    └─ grafana           预置 prometheus 数据源 + 概览仪表盘;卷 grafana_data
    └─ [profile=node] node-exporter   主机 CPU/内存/磁盘/网络
```

> nginx **只反代 `/api/`**,故 `/actuator/*`、`/doc.html`(knife4j)默认不对外;`/actuator/prometheus` 仅 compose 内网可达,不外泄。

---

## 1. 前置:服务器装 Docker(腾讯云 Ubuntu)

```bash
# 已装可跳过。装 Docker Engine + compose 插件:
curl -fsSL https://get.docker.com | sudo sh
sudo systemctl enable --now docker
docker version && docker compose version      # 两者都有版本号即就绪
```

腾讯云还需在**安全组**放行端口:对外只需 `80`(或 `443`);`3000`(grafana)/`9090`(prometheus)按需,生产建议只内网。

---

## 2. 第 1 步:配置 `.env`(必做,密钥全在这)

```bash
cd /path/to/digital-health-platform
cp .env.example .env
vi .env          # 填真实值
```

**必改项**:

| 变量 | 说明 |
|---|---|
| `MYSQL_ROOT_PASSWORD` | 内置 mysql root 密码(compose 启动强制要求,留 `change-me` 会起不来) |
| `MYSQL_PASSWORD` | 应用连接用户(`huiyiyun`)的密码 |
| `HUIYI_JWT_SECRET` | JWT 签名密钥,生产必改为 32+ 字符随机串 |
| `GF_SECURITY_ADMIN_PASSWORD` | Grafana admin 密码(起监控栈才需要) |

**按需填**(留空则走 stub,不计费):

- `HUIYI_KB_*`:要真实 RAG,设 `HUIYI_KB_EMBEDDING_IMPL=siliconflow`、`HUIYI_KB_CHAT_IMPL=siliconflow`、`HUIYI_KB_SILICONFLOW_API_KEY=sk-xxx`;
- `HUIYI_ALIYUN_CAPTCHA_*`:滑块验真要打阿里云才填(登录三态由库内 `system_config.captcha.mode` 控制);
- `VITE_AMAP_KEY`/`VITE_AMAP_SECURITY`:高德地图,留空前端降级占位地图(不影响网点 CRUD)。

> `.env` 已被根 `.gitignore` 忽略,绝不提交。`SPRING_PROFILES_ACTIVE` **留空**——容器不开 local profile(机密走 env,非 `application-local.yml`)。

---

## 3. 第 2 步:构建并启动

```bash
docker compose up -d --build
```

首次构建较久(后端拉 maven 依赖、前端 `npm ci`)。完成后看状态:

```bash
docker compose ps                  # 期望 mysql/redis/backend/frontend 都是 Up (healthy)
docker compose logs -f backend     # 看启动日志,等到 "Tomcat started on port 8080" + Flyway 建表完成
```

backend 的 `HEALTHCHECK` 走 `/actuator/health`,启动期(`start-period=60s`)内可能显示 `health: starting`,属正常(留给 Flyway 冷启动)。

---

## 4. 第 3 步:验证

```bash
# 从 backend 容器内探活
docker compose exec backend wget -qO- http://localhost:8080/actuator/health      # 期望 {"status":"UP",...}
docker compose exec backend wget -qO- http://localhost:8080/actuator/prometheus | head   # 期望 prometheus 指标文本
```

浏览器开 `http://<服务器IP>/`(默认 `WEB_PORT=80`)→ 落地页 / 登录页可用即前端通;登录进系统即前后端联调通。

---

## 5. 第 4 步:监控栈(Prometheus + Grafana,可选)

```bash
docker compose --profile monitor up -d --build
```

- **Grafana**:`http://<服务器IP>:3000`,账号 `admin` / 密码见 `.env` 的 `GF_SECURITY_ADMIN_PASSWORD`。
- 首启 provisioning **自动**建好 Prometheus 数据源 + 导入「慧医云 概览」仪表盘(6 面板:HTTP 请求速率 / p95 延迟、JVM 堆内存 / 线程数、进程 CPU、GC 频率),无需手点。
- 面板无数据?确认 backend 的 `/actuator/prometheus` 有输出(第 3 步),且 prometheus target 是 `UP`(Grafana → Explore 或 prometheus `http://<IP>:9090/targets`)。

**主机指标**(2C2G 小机可选,省内存可不挂):

```bash
docker compose --profile node up -d node-exporter
```

---

## 6. 运维速查

```bash
docker compose ps                       # 看状态
docker compose logs -f --tail=200 backend     # 跟后端日志
docker compose restart backend          # 仅重启后端
docker compose up -d --build backend    # 改了后端代码后重建+重启
docker compose down                     # 停全部(卷数据保留)
docker compose down -v                  # 连卷数据一起删(慎!清空 MySQL/Redis/Grafana 数据)
```

**备份 MySQL 卷**:

```bash
docker compose exec mysql sh -c 'mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --all-databases --routines --triggers' > backup-$(date +%F).sql
```

---

## 7. 切腾讯云托管库(两者兼容)

代码/镜像都不用动,只改 `.env`,然后重启 backend:

```bash
# .env 改这几行 → 指向托管库
MYSQL_HOST=gz-cdb-xxx.sql.tencentcdb.com
MYSQL_PORT=3306
MYSQL_DATABASE=<托管库实际库名>
MYSQL_USER=<托管库账号>
MYSQL_PASSWORD=<托管库密码>
```

```bash
docker compose stop mysql          # 停掉无人用的内置 mysql 省资源
docker compose up -d backend       # backend 重启即连托管库
```

Redis 同理:改 `REDIS_HOST`/`REDIS_PORT`/`REDIS_PASSWORD` → `docker compose stop redis` → `docker compose up -d backend`。
> 托管库需在云控制台预先建好库(`MYSQL_DATABASE` 同名),且账号有该库 DDL 权限(Flyway 建表)。

---

## 8. 加固(生产建议)

- **Redis 设密码**:编辑 `docker-compose.yml` 的 `redis` 服务,`command` 改 `["redis-server","--appendonly","yes","--requirepass","你的密码"]`,并在 `.env` 设同名 `REDIS_PASSWORD`,再 `docker compose up -d redis backend`。
- **收窄端口**:生产只对外的服务暴露 `80`/`443`;`.env` 里把 `BACKEND_PORT`/`PROMETHEUS_PORT`/`GRAFANA_PORT` 留空或注释掉对应 `ports:` 映射,让它们仅内网可达。
- **HTTPS**:在 frontend 容器前再挂一层宿主 nginx/caddy 做 TLS,或换带 SSL 的 nginx 镜像 + 挂证书卷(证书不入库)。
- **密钥轮换**:`.env` 改 `HUIYI_JWT_SECRET` 后需让所有用户重登(旧 token 失效)。

---

## 9. 排错清单

| 现象 | 排查 |
|---|---|
| `compose up` 报 `MYSQL_ROOT_PASSWORD is missing` | 没做第 1 步,或 `.env` 里该项还是 `change-me-root` 占位 |
| backend 一直 `health: starting` / 起不来 | `docker compose logs backend` 看根因;常见:Flyway 迁移失败、连不上 mysql、`HUIYI_JWT_SECRET` 太短 |
| backend 连不上 mysql | 确认 `docker compose ps` 里 mysql 是 `healthy`;切托管库时 `MYSQL_HOST/PORT/USER/PASSWORD` 是否都对、安全组是否放行 |
| 表名大小写报错 / 迁移挂 | 内置 mysql 已设 `lower_case_table_names=1`;若是**已存在数据的卷**首次想改此参数,需 `docker compose down -v` 清卷重建(该参数必须建库时定) |
| 端口冲突(`port is already allocated`) | 宿主 80/8080 被占;改 `.env` 的 `WEB_PORT`/`BACKEND_PORT` |
| Grafana 大盘无数据 | backend `/actuator/prometheus` 是否有输出;prometheus targets 是否 `UP`(`http://<IP>:9090/targets`) |
| 前端地图空白 | `VITE_AMAP_KEY` 未注入;留空为降级占位(正常),要真地图需 build args 传 key 并 `--build` 重建 frontend |
| OOM / 容器被杀 | 服务器内存不足;2C2G 建议不开 `--profile node`,并给 backend 限内存(`deploy.resources`,或 `JAVA_OPTS` 调小堆) |

---

## 10. 文件清单

| 文件 | 作用 |
|---|---|
| `docker-compose.yml` | 全栈编排(服务/卷/网络/profile) |
| `.env.example` | 环境变量样例(入库);`cp` 成 `.env` 填真值 |
| `backend/Dockerfile` | 后端多阶段构建(JDK22 编 → JRE21 跑) |
| `backend/.dockerignore` | 挡 `target/`、`application-local.yml` 等进镜像 |
| `frontend/Dockerfile` | 前端多阶段构建(node → nginx) |
| `frontend/nginx.conf` | nginx 配置(`/api/` 反代 `backend:8080`) |
| `frontend/.dockerignore` | 挡 `node_modules/`、`dist/`、`.env.local` |
| `deploy/prometheus.yml` | Prometheus 采集配置 |
| `deploy/grafana/provisioning/` | Grafana 自动建数据源 + dashboard provider |
| `deploy/grafana/dashboards/huiyiyun-overview.json` | 概览仪表盘(6 面板) |

> 旧的 `deploy/SETUP.md`(手动 jar+dist+nginx 部署)保留,容器化是新增并行路径,不删旧。
