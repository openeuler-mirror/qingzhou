# qingzhou-app-oauth

轻舟平台的 OAuth 2.0 / OpenID Connect 1.0 授权服务器应用。支持授权码（含 PKCE）、密码、客户端凭证、
刷新令牌、隐式模式，OIDC ID Token、OIDC Discovery、JWKS、用户信息、令牌内省、令牌撤销和 RFC 8414 元数据；
同时提供接入客户端与资源拥有者管理界面。

- 应用 code：`qingzhou-app-oauth`
- 端点前缀：`/oauth-server`
- 存储：平台 Store 组件（后端由平台实例配置决定，默认内存，可切换为文件）
- 依赖：平台 `qingzhou-store`、`qingzhou-http-server`、`qingzhou-json`、`qingzhou-crypto`

## 1. 数据存储

客户端、用户、授权码与令牌统一保存在平台 Store 组件中，应用不再维护自己的数据库、建表脚本和连接池配置。
存储后端由平台实例配置决定（默认内存，也可切换为文件），应用无需感知具体数据库类型；后续数据库支持由平台统一提供。

```properties
app~qingzhou-app-oauth.seed_demo=true
```

- `seed_demo=true` 写入演示客户端与用户；演示客户端 scope 含 `openid profile email read write`，
  演示口令仅用于试用环境。
- 内存后端进程重启后数据清空；文件后端持久化到实例数据目录，具体位置见平台 Store 配置。
- 升级提示：旧版本保存在应用内 H2 或应用内存中的客户端、用户与令牌不会迁移到平台 Store，升级后需重新创建。

## 2. 应用配置项

前缀：`app~qingzhou-app-oauth.`

| 配置项                                            | 默认                                | 说明                                                           |
|------------------------------------------------|-----------------------------------|--------------------------------------------------------------|
| `seed_demo`                                    | `false`                           | 写入 `test_client/test_secret`、`admin/admin123`、`test/test123` |
| `implicit_enabled`                             | `false`                           | 是否允许 `response_type=token/id_token/id_token token`           |
| `pkce_required`                                | `false`                           | 是否全局强制 PKCE（客户端也可单独开启）                                       |
| `revoke_allow_anonymous`                       | `true`                            | 允许仅携带 token 的匿名注销；设为 `false` 则严格校验客户端凭据                      |
| `issuer`                                       | 空                                 | 授权服务器 issuer；为空时按请求 Host 推导；OIDC 需保持稳定                       |
| `scopes_supported`                             | `read,write,openid,profile,email` | 发现端点公布的 scope                                                |
| `oidc_private_key`                             | 空                                 | 可选，PKCS#8 RSA 私钥（PEM）；为空时启动生成临时密钥                            |
| `oidc_key_id`                                  | 空                                 | 可选，JWKS/ID Token 的 kid；为空时按公钥摘要生成                            |
| `default_scope`                                | `read`                            | 未申请 scope 时的默认值                                              |
| `access_token_ttl`                             | `7200`                            | 访问令牌默认有效期（秒）                                                 |
| `refresh_token_ttl`                            | `604800`                          | 刷新令牌默认有效期（秒）                                                 |
| `auth_code_ttl`                                | `600`                             | 授权码有效期（秒）                                                    |

客户端可单独设置 `access_token_ttl`、`refresh_token_ttl`，覆盖全局默认值。

## 3. HTTP 端点

端点以“免登录”方式注册；协议错误返回 JSON，授权端点错误在 redirect_uri 合法时按 OAuth 规范回跳。

| 端点                                                     | 方法       | 用途                       |
|--------------------------------------------------------|----------|--------------------------|
| `/oauth-server/authorize`                              | GET/POST | 登录授权页，签发授权码或隐式令牌；支持 PKCE |
| `/oauth-server/token`                                  | POST     | 授权码、密码、客户端凭证、刷新令牌        |
| `/oauth-server/userinfo`                               | GET/POST | Bearer 访问令牌换取用户信息        |
| `/oauth-server/introspect`                             | POST     | 令牌内省（RFC 7662）           |
| `/oauth-server/revoke`                                 | POST     | 令牌撤销（RFC 7009）           |
| `/oauth-server/.well-known/oauth-authorization-server` | GET      | OAuth 授权服务器元数据（RFC 8414） |
| `/oauth-server/.well-known/openid-configuration`       | GET      | OIDC Discovery 元数据       |
| `/oauth-server/jwks.json`                              | GET      | ID Token 验签公钥（JWKS）      |

客户端认证支持：

- `client_secret_basic`（`Authorization: Basic ...`，凭据按表单规则编码）
- `client_secret_post`（表单 `client_id` + `client_secret`）
- `none`（公开客户端；授权码流程必须配合 PKCE，建议同时设置 `require_pkce=true`）

授权码流程支持 PKCE `plain` 与 `S256`；授权码一次性使用、默认 10 分钟过期。仅当客户端授予类型包含
`refresh_token` 时才签发刷新令牌，刷新令牌默认轮换、旧刷新令牌立即失效；`client_credentials` 与隐式模式不签发刷新令牌。

### OIDC 支持

客户端 `scope` 包含 `openid` 时启用 OIDC；`profile` 返回昵称/用户名/角色，`email` 返回邮箱。
已有客户端需把 `openid`（以及 `profile`/`email`）加入客户端 scope 后重新保存；服务端
`scopes_supported` 也建议包含这些 scope。
授权码流程在 `/token` 响应中增加 `id_token`；隐式流程支持：

- `response_type=id_token`：只返回 ID Token；
- `response_type=id_token token`：返回 Access Token 与 ID Token；
- 隐式 ID Token 必须携带 `nonce`。

ID Token 使用 RS256 签名，Claims 包括 `iss/sub/aud/exp/iat/auth_time/nonce/at_hash`，按 scope 附带
`name/preferred_username/email/role/roles`。客户端通过 `jwks_uri` 获取公钥验签。

默认每次启动生成临时 RSA 密钥，重启后旧 ID Token 将无法用新 JWKS 验签；生产环境建议通过
`oidc_private_key` 配置固定的 PKCS#8 RSA 私钥（PEM），并用稳定的 `issuer`。properties 中可将私钥
写成单行并把换行写成 `\n`；`oidc_key_id` 可固定 `kid`，便于密钥轮换时区分。

## 4. 快速开始

```properties
app~qingzhou-app-oauth.seed_demo=true
```

```bash
BASE=http://127.0.0.1:7900/oauth-server
AUTH='-u test_client:test_secret'

# 客户端凭证（test_client 默认使用 client_secret_basic）
curl -s $AUTH -X POST "$BASE/token" -d 'grant_type=client_credentials&scope=read'

# 密码模式
TOKEN=$(curl -s $AUTH -X POST "$BASE/token" \
  -d 'grant_type=password&userName=admin&password=admin123&scope=read')

# 用户信息
curl -s "$BASE/userinfo" -H "Authorization: Bearer <access_token>"

# 内省 / 撤销
curl -s $AUTH -X POST "$BASE/introspect" -d "token=<access_token>"
curl -s $AUTH -X POST "$BASE/revoke" -d "token=<access_token>"

# 发现
curl -s "$BASE/.well-known/oauth-authorization-server"
curl -s "$BASE/.well-known/openid-configuration"
curl -s "$BASE/jwks.json"
```

OIDC 授权码 + PKCE 流程（scope 必须含 `openid`，建议带 `nonce`）：

1. 浏览器访问
   `/oauth-server/authorize?response_type=code&client_id=test_client&redirect_uri=...&scope=read&state=...&code_challenge=...&code_challenge_method=S256`
2. 登录并同意后，回调地址带 `code`；
3. `POST /oauth-server/token` 使用 `grant_type=authorization_code`、`code`、`redirect_uri`、`code_verifier` 换取令牌；
   当 scope 含 `openid` 时响应中同时返回 `id_token`。

OIDC 隐式示例（需 `implicit_enabled=true` 且客户端登记 `implicit`）：

```text
/oauth-server/authorize?response_type=id_token&client_id=test_client&redirect_uri=...&scope=openid%20profile%20email&state=...&nonce=...
```

## 5. 管理控制台

管控台提供两个一级菜单：

- **接入客户端**（`client`）：`client_id`、`client_secret`、`client_name`、多个 `redirect_uri`、
  `grant_types`、`scope`、`token_endpoint_auth_method`、`require_pkce`、令牌 TTL、`enabled`。
- **资源拥有者**（`user`）：`userName`、`password`、`nickname`、`email`、`roleName`、`enabled`。

**接入客户端与资源拥有者是两套账号，不能混用：**

- 授权页登录、密码模式使用“资源拥有者”的 `userName` / `password`；
- `client_id` / `client_secret` 只用于 OAuth 客户端认证，不是登录账号；
- 默认 `seed_demo=false`，新建应用后必须在“资源拥有者”中先创建用户，否则授权页会提示尚未创建资源拥有者账号；
- 新增用户时密码必填；编辑用户时密码留空表示保留原密码，填写新值即重置密码；
- 演示模式创建的用户为 `admin/admin123` 与 `test/test123`。

`client_secret` 与 `password` 新写入只保存加盐迭代摘要；新增/修改时填写明文，编辑时留空保留原值，界面不回显摘要。
为兼容平台 Store 中历史/外部导入数据，校验时还接受平台全局密钥 AES 密文与早期明文值；密文/明文不会进入 PBKDF2，
只有摘要格式才做摘要校验，并对口令长度与盐长度设上限，避免异常历史值造成长时间计算。建议在升级后重置一次历史客户端密钥，使存储恢复为摘要。
授予类型为多选下拉，选项使用简体中文；新增时默认勾选“授权码模式”（`authorization_code`），留空时也按该值保存。
需要密码、客户端凭证、刷新令牌或隐式模式时请显式勾选；其中刷新令牌还需同时勾选“刷新令牌”才会签发。
客户端认证方式为单选下拉，默认“HTTP Basic 客户端密钥”（`client_secret_basic`）。`client_secret` 默认非必填：
认证方式为 HTTP Basic / 表单提交时新增必填，公开客户端可留空，编辑时留空保留原值。`scope` 留空时使用平台默认范围 `read`；
访问令牌、刷新令牌有效期默认分别为 `7200`、`604800` 秒，清空后使用全局配置。`启用`、`强制 PKCE` 为开关。下拉选项文案
只用于界面展示，落库与协议端点仍使用 `authorization_code`、`client_secret_basic` 等标准值；通过 REST 接口提交时这些字段
既接受标准值，也接受界面文案。

每个接入客户端行提供 **“接入示例”** 操作，在管理端弹层中直接展示该客户端的接入说明，不再单独打开页面。
弹层包含端点、授权模式、scope、回调地址和 curl 示例；示例地址优先取配置的 `issuer`，未配置时按服务监听端口生成，
如通过其他域名或端口访问管理端，请将示例中的 `http://localhost:<port>` 替换为实际地址。

同样的说明页仍可通过以下地址直接访问，便于按 client_id 分享给客户端开发方：

```text
/oauth-server/guide?client_id=<client_id>
```

页面为只读 HTML，**不包含 client_secret**，命令中使用 `<YOUR_CLIENT_SECRET>` 占位；如客户端是 `none`
公开客户端则显示“无需密钥”。该地址是公开只读页面，如不希望暴露客户端配置，请不要对外发布。

## 6. 构建

```bash
mvn -pl apps/qingzhou-app-oauth -am clean package -DskipTests
```

产物 `apps/qingzhou-app-oauth/target/qingzhou-app-oauth.jar` 是普通应用 jar，不再打包任何数据库驱动；
存储由平台运行时统一提供。放入 `<实例>/apps/` 后重启轻舟即可。

## 7. 安全与兼容性

- 授权码、刷新令牌一次性/轮换；客户端密钥与用户口令只存摘要。
- `redirect_uri` 精确匹配，支持多个登记值；授权码/隐式模式必填，仅客户端凭证/密码模式可留空；拒绝 CRLF 与 fragment。
- 接入客户端新增/更新的校验错误会以 400 + 可读消息返回表单，不再表现为无说明的“操作失败”。
- 接入示例页为只读 HTML，不包含 client_secret；公开客户端无需密钥。
- 登录失败按来源+客户端限流；授权页禁止被 iframe 嵌入，响应禁止缓存。
- 授权页表单是同源 POST；反向代理必须保留浏览器 `Host`，否则平台跨站写保护会返回 403。
- 在 sandboxed iframe/WebView 等不透明来源中，浏览器会发送字面量 `Origin: null`；本应用仅对授权端点
  `/oauth-server/authorize` 显式允许该来源，其他端点仍返回 403。该例外不适用于携带 Cookie 会话的接口。
- 授权页登录使用“资源拥有者”账号；`client_id`/`client_secret` 不是用户账号。
- 注销端点默认允许 token-only 调用（不携带客户端凭据）；严格 RFC 7009 部署可设
  `app~qingzhou-app-oauth.revoke_allow_anonymous=false`，此时客户端必须使用 Basic 或
  `client_id`+`client_secret`。注销只销毁令牌，不签发令牌；token 建议放 POST body。
- 访问令牌不透明，内省返回 `iss/aud/sub/exp/iat/nbf` 等标准字段。
- ID Token 为 RS256 JWT，通过公开 JWKS 验签；授权码流程的 `nonce` 会原样写入 ID Token。
- SQL 使用标准类型与字符串主键；分页按数据库方言适配 `LIMIT/OFFSET` 或 `OFFSET/FETCH`。
- OIDC 当前支持授权码、隐式 ID Token 与 Discovery/JWKS；暂不支持动态客户端注册、OIDC Session Management、
  Front-Channel/Back-Channel Logout、ID Token 加密与设备码流程。
