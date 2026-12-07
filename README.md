# wellspring

RayChi 的内容 API，使用 Spring Boot、Java 21 和 PostgreSQL。为 [lantern](https://github.com/raychi-space/lantern) 与 [inkwell](https://github.com/raychi-space/inkwell) 提供内容、会话和附件能力。

## 本地开发

需要 Java 21、Maven 3.9+、Docker Compose。首次启动将 [环境示例](.env.example) 复制为 `.env`，为本地数据库设置密码并填写管理员配置。可以用 `htpasswd -nBC 12 admin` 生成 BCrypt 哈希，将冒号后的部分填入 `RAYCHI_ADMIN_PASSWORD_HASH`，在 `.env` 中用单引号包裹。该初始化配置适用于尚无管理员的数据库。

```bash
docker compose up -d --wait postgres
set -a
source .env
set +a
mvn spring-boot:run
```

API 默认在 `http://127.0.0.1:8080`。本地 Compose 将 PostgreSQL 映射到 `5433`。

## 接口与验证

- [站点 OpenAPI](docs/api/openapi-v0.2.json)
- [兼容的文章接口 OpenAPI](docs/api/openapi-v0.1.json)

```bash
mvn test
mvn package
```

日常 [CI](.github/workflows/ci.yml) 使用独立的 PostgreSQL 17 测试库执行 `mvn -B verify`，检查名称为 `test (postgresql)`。在本地给 `RAYCHI_TEST_POSTGRES_URL`、`RAYCHI_TEST_POSTGRES_USER` 和 `RAYCHI_TEST_POSTGRES_PASSWORD` 配置一次性测试库，也可走同一测试路径。测试库名必须以 `_test` 结尾。

[历史数据库迁移工作流](.github/workflows/legacy-migration.yml) 在迁移工具、SQL 或 Java 迁移、Maven 配置及其测试变更时运行，也可手动触发。它用隔离的 MySQL 8.4 和 PostgreSQL 17 验证历史 MySQL schema 升级及 V14–V16 的离线复制、指纹核对和失败回滚。历史库可用 Compose 的 `legacy-mysql` profile 启动，离线迁移仍使用 JAR 中的 `DatabaseTransfer --copy/--verify`。

### 拾阅

拾阅数据由 AIHOT 提供。公开站读取 `GET /api/v1/public/reading/discovery`，管理台通过 `/api/v1/admin/reading/aihot/` 下的接口管理 RSS、模型和限额。为本机 AIHOT 配置 `RAYCHI_READING_AIHOT_URL`，管理操作还需要与本地 AIHOT API 匹配的 `RAYCHI_READING_AIHOT_MANAGEMENT_TOKEN`。

关闭连接时，公开接口返回 `available: false`。已启用连接但上游中断时，接口可返回同一查询的近期缓存；没有可用缓存时返回 `available: false`。旧博客抓取、标题翻译、书架和来源写接口已退役。现有 `reading_settings`、`reading_sources`、`reading_articles` 和 Agent Core 助手均保留。

### 回收站预览

已登录管理员可用 `GET /api/v1/admin/trash/{id}` 查看最后保存的标题、Markdown 正文和封面。响应使用 `Cache-Control: no-store`，正文中的托管图片由管理附件接口读取。草稿、已发布内容及已永久删除的内容在这个接口上均返回 404。

### 管理员昵称

`PUT /api/v1/auth/nickname` 使用当前管理员会话和 CSRF，接受 `{nickname}`。服务端去除首尾空白，要求 1–100 个 UTF-16 码元，并拒绝控制字符。成功返回更新后的会话；重复保存同一昵称也返回成功。昵称只供管理台显示，登录用户名、密码、凭据版本与已有会话保持原值。

会话查询和登录响应均包含 `nickname`。已有账户初始显示登录用户名，匿名会话返回 `null`。PostgreSQL V3 / MySQL V16 为管理员账户增加可空昵称。离线 MySQL → PostgreSQL 工具支持 V14–V16 源库，V16 昵称与其他字段一并复制和校验。

### 访问地图

`GET /api/v1/admin/analytics/map` 为已登录管理员返回按地区聚合的地图点。按日期和筛选条件在原始记录保留期内按 IP 去重，响应包含覆盖期、未定位数和聚合计数。字段见 OpenAPI。访问统计内核需支持对应的 v2 地图接口。
