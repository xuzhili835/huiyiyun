# 慧医云 · 本地与部署搭建指引(Phase 0)

> 前后端独立仓库:`backend/`、`frontend/`。本文件是部署/联调的操作指导,**不替你执行**——每条命令都附说明,改完用 `grep` 验证。

## 0. 版本基线

| 组件 | 版本 | 备注 |
|---|---|---|
| JDK | **17** | 源/目标 17;勿用 21/25 独有 API |
| Maven | 3.8+ | 必须带 `-s settings.xml`(aliyun 镜像),需联网 |
| MySQL | 8.0 | utf8mb4 |
| Node | 18+ (实测 22.14) | npm 10+ |
| Redis | 7.x | Phase 3 起必需;Windows 无原生版,走 WSL2 |

## 1. MySQL 建库建表

```bash
mysql -uroot -p < backend/src/main/resources/db/schema.sql
```
- 说明:脚本首行 `CREATE DATABASE IF NOT EXISTS huiyiyun …` 并 `USE huiyiyun`,随后建 18 张表。
- 验证:`mysql -uroot -p -e "USE huiyiyun; SHOW TABLES;"` 应列出 18 张表。

## 2. 后端配置(敏感信息不入库)

复制示例为本地配置(已被 `.gitignore`):
```bash
cp backend/src/main/resources/application-local.yml.example backend/src/main/resources/application-local.yml
```
编辑 `application-local.yml`,填入你的 MySQL 密码与一个足够长的 JWT 密钥:
```yaml
spring:
  datasource:
    url: jdbc:mysql://localhost:3306/huiyiyun?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
    username: root
    password: <你的MySQL密码>
huiyi:
  jwt:
    secret: <一段不少于32字符的随机串>
```

## 3. 启动后端(IntelliJ IDEA)

1. IDEA 打开 `backend/` 为 Maven 项目,Project SDK 选 **JDK 17**(Temurin)。
2. 运行配置 `HuiyiApplication`,VM 参数或 active profiles 二选一:
   - 运行配置里加 `--spring.profiles.active=local`,或
   - 直接设环境变量 `MYSQL_PASSWORD`、`HUIYI_JWT_SECRET`。
3. 首次启动日志应见 `seed done`(幂等 seed,仅首启写入;已有数据则 `seed skipped`)。
4. 接口文档:`http://localhost:8080/doc.html`(Knife4j)。

> 命令行等价(本机若有 Maven):`cd backend && mvn -s settings.xml spring-boot:run`

### 默认账号
| 账号 | 密码 | 角色 |
|---|---|---|
| admin | admin123 | 管理员(0)|
| doctor01 | doctor123 | 医师(3)|

> **万能验证码 `194382`** 仅用于后续邮箱/短信验证的 dev 联调;**登录本身走图形验证码,不绕过**。prod 由 Profile 关闭万能码。

## 4. 启动前端

```bash
cd frontend && npm install && npm run dev
```
- 默认 `http://localhost:5173`,`/api` 由 Vite 代理到 `http://localhost:8080`(见 `vite.config.js`)。
- 打开 `http://localhost:5173` → 落地页;点「进入工作台」→ 登录(`admin / admin123` + 图形验证码)→ 管理员工作台。

## 5. 生产部署(腾讯云 Ubuntu,参考)

1. 后端:`mvn -s settings.xml clean package -DskipTests` → `java -jar backend/target/huiyiyun-platform-0.1.0.jar`(`nohup` / systemd 托管,监听 8080)。
2. 前端:`npm run build` → 产物在 `frontend/dist/`。
3. Nginx 托管 `dist/` 并反代 `/api/` 到 8080,见 `nginx.conf.example`。
4. Redis(Phase 3):WSL2 内 `apt install redis-server`,systemd 托管。
5. **改完 nginx 先 `-t` 再 `reload`**:
   ```bash
   sudo nginx -t && sudo nginx -s reload
   ```

> ⚠️ 中国大陆部署:Google Fonts CDN 可能不可达。落地页/工作台字体可换为本地托管或国内 CDN,否则字重回退到系统字体(不影响功能)。

## 6. 验收清单(对照 spec §8)

- [ ] 落地页视觉与动效 = v12(分子组装、count-up、供应链点亮、地图 pin、规模滚动、秒级时钟、流水 ticker 常驻)。
- [ ] 「进入工作台」→ 登录页;`admin/admin123` + 正确验证码登录成功。
- [ ] 各类错误提示正确:验证码错误、密码错误、账号锁定(连续 5 次)。
- [ ] `/admin` 各区块来自**真实** `/dashboard`(KPI/趋势/流水/库存预警/职称分布/近期动态)。
- [ ] 18 表已建;seed 幂等;admin/doctor01 可登录。
- [ ] 无 token / 过期 → 401 → 前端跳登录;越权角色访问管理员接口 → 403。
- [ ] 图形验证码出图且校验;`194382` 常量与 `CaptchaStore` 抽象就位。
- [ ] 统一返回 `R<T>`、业务码、全局异常生效(见 `/doc.html`)。
- [ ] JDK 17 编译通过:`mvn -s settings.xml -q -DskipTests compile`。
