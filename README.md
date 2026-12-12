# Sharp 管理平台

前后端分离的管理平台。后端 **Java (Spring Boot 3 + JPA)** + **MySQL**，前端 **Vue 3 + Vite + Element Plus**。

当前已实现「**邮箱管理**」模块：选择邮箱类型 → 粘贴原始信息 → 自动按结构拆分 → 表格展示并入库。

「**邮件取件**」模块（复刻 [2fa.run/mail](https://2fa.run/mail/)）：用 Outlook 的 `refreshToken + clientId` 经微软 OAuth2 换取 access_token，再通过 Microsoft Graph 实时拉取收件箱 / 垃圾箱的最新邮件并自动提取验证码。凭据可粘贴原始串、从已入库账号选择，或手动填写。相关配置见 `application.yml` 的 `mail-reader.*`（OAuth 端点 / scope / Graph 基址 / 超时，均可用环境变量覆盖）。

> 为何用 Graph 而非 IMAP：个人账号(outlook.com/hotmail/live)的 IMAP OAuth2 自 2024-12 起存在微软服务端回归（token 认证成功但 IMAP 会话被拒），Graph REST 接口不受影响。因此 token 需具备 `Mail.Read` 权限（受众为 `graph.microsoft.com`）。

## 从已存 Gmail 账号取件

1. 在 Google 账号开启两步验证，为 Sharp 生成一个应用专用密码。[Google 应用专用密码](https://myaccount.google.com/apppasswords)
2. 在「邮件取件」依次选择 Gmail、「应用专用密码」和「从已存账号」，搜索并选中邮箱。首次使用时，输入 Google 生成的密码，点击「验证并保存」。
3. 连接建立后，选择收件箱或垃圾邮件，点击「取件」查看邮件列表。可以切换到同一个 Sharp 用户已连接的其他 Gmail 账号。

也可以选择「手动填写」，输入 Gmail 地址和应用专用密码后点击「取件并保存」。成功后，邮箱会出现在「从已存账号」中，下次选中即可取件。

已验证的应用专用密码由后端加密保存，与当前 Sharp 用户和邮箱绑定。重启后端后仍可直接取件。点击「解除绑定并移除密码」会删除保存的凭据，Google 撤销密码后可重新验证。

启动脚本使用 `backend/.sharp-data/gmail` 保存凭据和加密密钥。可用环境变量 `GMAIL_APP_PASSWORD_STORE_DIR` 指定其他持久目录。部署或迁移时，相关数据依赖同目录下的 `key.bin`。

## 配置 Gmail 的 Google OAuth 授权

1. 在 Google Cloud 项目中启用 Gmail API。配置 Google Auth Platform 的同意屏幕和 `https://www.googleapis.com/auth/gmail.readonly` 权限。对于处于测试状态的外部应用，把要登录的 Google 账号加入测试用户。
2. 创建「Web 应用」类型的 OAuth 客户端，在「已获授权的重定向 URI」中添加 `http://localhost:5173/mail-reader`。部署到服务器时，添加实际的 HTTPS 邮件取件页面地址。
3. 在启动后端的环境中设置 `GMAIL_OAUTH_CLIENT_ID` 和 `GMAIL_OAUTH_CLIENT_SECRET`。服务器部署时同时设置 `GMAIL_OAUTH_REDIRECT_URI`，值应与 Google Cloud 中登记的地址逐字一致。重启后端使配置生效。
4. 用浏览器打开 [邮件取件](http://localhost:5173/mail-reader)，从与回调 URI 相同的域名和端口登录 Sharp。选择 Gmail 和「Google 授权」，在 Google 页面登录并同意只读访问。回到取件页后选择收件箱或垃圾邮件，点击「取件」。

Google 授权连接随访问令牌过期而失效，后端重启后需要重新授权。浏览器只保留当前标签页的连接 ID，Google 访问令牌保存在后端内存中。[Google OAuth 设置说明](https://developers.google.com/identity/protocols/oauth2/web-server)

## 目录结构

```
Sharp/
├── backend/          # Spring Boot 后端
│   ├── src/main/java/com/sharp/
│   │   ├── entity/            # 实体（email_account 表）
│   │   ├── repository/        # JPA Repository
│   │   ├── service/           # EmailParserService（原始信息拆分）+ EmailAccountService + MailReaderService（OAuth2 + Graph 取件）
│   │   ├── controller/        # REST 接口
│   │   ├── dto/ common/ config/
│   │   └── SharpApplication.java
│   └── src/main/resources/
│       ├── application.yml     # 数据库配置（支持环境变量覆盖）
│       └── schema.sql          # 数据库表结构设计（参考 / 手动初始化）
└── frontend/         # Vue 3 前端
    └── src/
        ├── views/EmailManage.vue   # 邮箱管理页面
        ├── views/MailReader.vue    # 邮件取件页面（复刻 2fa.run/mail）
        ├── views/Dashboard.vue
        ├── layout/Layout.vue        # 侧边栏 + 多页面框架
        ├── api/  router/
        └── main.js
```

## 三种邮箱的原始信息结构

| 类型 | 分隔符 | 字段顺序 |
|------|--------|----------|
| `@gmail.com` | `\|` | 邮箱 \| 密码 \| 备用邮箱 \| key \| 年份 \| 国家 \| 辅助验证码 \| 链接 \| Antigravity 授权链接 |
| `@012e.com` | `-{3,}`（容忍 `---`/`----`） | 邮箱 → 密码 → 取件链接 |
| `@outlook.com` | `----` | 邮箱 → 密码 → refreshToken → clientId → 说明 → `cookie` → cookie 值 |

## 数据库表 `email_account`

一张表容纳三种邮箱拆分后的全部字段（不适用的字段留空），并保留 `raw_data` 原始信息。详见 `backend/src/main/resources/schema.sql`。JPA 已配置 `ddl-auto=update`，首次启动会自动建库建表。

## 快速开始

### 1. 后端（需 Java 17+ 与 MySQL）

> 数据库的完整搭建与远程连接流程见 [docs/DATABASE.md](docs/DATABASE.md)。
> 推荐用项目根目录的 `run-backend.sh`（含连接信息，已 gitignore）一键启动。

```bash
cd backend
# 数据库连接可用环境变量覆盖，默认 127.0.0.1:3307 / root / 库名 sharp
export DB_HOST=localhost DB_PORT=3306 DB_NAME=sharp DB_USERNAME=root DB_PASSWORD=你的密码
mvn spring-boot:run
# 启动后监听 http://localhost:8080
```

### 2. 前端（需 Node 18+）

```bash
cd frontend
npm install
npm run dev
# 打开 http://localhost:5173 （已配置 /api 代理到后端 8080）
```

## 主要接口

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/email/parse` | 解析预览（不入库），支持多行 |
| POST | `/api/email/save`  | 解析并入库 |
| GET  | `/api/email/list`  | 分页查询（`emailType`、`keyword`、`page`、`size`） |
| PUT  | `/api/email/{id}`  | 更新单条 |
| DELETE | `/api/email/{id}` | 删除 |
