1. 使用：执行 mvn clean install，将 jar 包放到 qingzhou apps 下即可，无需任何人工配置。
   同时兼容 Nacos 2.x 与 3.x，启动后自动识别服务端版本并切换到对应接口。
2. 菜单：
   - Nacos 仪表盘：服务端版本/运行模式/鉴权、命名空间与服务规模、实例与客户端数、CPU/负载、集群节点与 Raft 主节点、
     就绪/存活探针；数值型指标同时作为平台监视指标（monitor_value）上报。
   - 服务管理：服务目录分页（实例数/健康实例数/集群数）、详情（首个实例 IP/端口/权重/元数据）、注册实例、删除服务。
     删除仍有实例的服务时会先注销实例再删除，避免 Nacos 报 "service is not empty"。
   - 配置列表：按命名空间、Data Id 检索，详情/新增/更新/删除；记录标识由"命名空间+分组+Data Id"编码，翻页或直接打开详情都不会丢定位。
   - 命名空间：名称/ID/描述/配置数/配额，新增/修改/删除；public 空间只读。
   - 集群节点：成员地址、状态、版本、Raft 端口与主节点、访问失败次数、最后刷新时间与完整扩展信息。
3. 自动发现：应用按 Qingzhou-Detection-* 清单自动探测本机已安装/运行的 Nacos，每个安装目录各起一个实例，
   同机多个 Nacos 并列管理、互不干扰；安装路径与服务地址在"Nacos 仪表盘"里显示，用于区分实例。
   探测来源：conf/application.properties 等特征文件、环境变量 NACOS_HOME、扫描根下的安装目录（一层）、
   运行中进程（关键字 nacos-server.jar / nacos.nacos，安装目录取自 -Dnacos.home）。
4. 连接信息：端口与凭据全部取自该实例的 conf/application.properties，不做人工设置。
   - 端口：server.port（2.x）或 nacos.server.main.port（3.x），缺省 8848。
     3.x 的控制台端口（nacos.console.port，默认 8080）与主端口已解耦，本应用只访问主端口上的运维 API，无需配置控制台端口。
   - 接口：2.x 走 /nacos/v1/*；3.x 走 /nacos/v3/admin/*（3.2.0 起 v1/v2 接口已从主发行包移除，会自动切换）。
   - 2.x 鉴权：nacos.core.auth.enabled=false 时直接访问；开启时用
     nacos.core.auth.plugin.nacos.token.secret.key 在本地签发 accessToken（密钥未配置时取 Nacos 内置默认值），
     因此无需录入账号密码。
   - 3.x 鉴权：管理接口按用户身份鉴权，自签 token 会被拒；改用控制台访问服务端时使用的
     nacos.core.auth.server.identity.key/value 作为请求头（应用自动读取），同样无需录入账号密码。
     若 3.x 开启了 nacos.core.auth.admin.enabled 却未配置 server.identity，Nacos 自身无法启动控制台链路，
     应用会在报错里提示补齐这两项配置。
5. 限制：
   - 3.2.0 起 Nacos 移除了 operator/metrics 等进程级指标接口：仪表盘的"服务数/实例数"由服务目录汇总，
     CPU、负载、客户端数、订阅数显示为 "-"，不做估算；2.x 与 3.0/3.1 仍按原接口展示。
   - 仅支持 Nacos 内置鉴权（nacos.core.auth.system.type=nacos），ldap 等外部鉴权插件需另行适配。
   - 2.x 签发 token 依赖 nacos.core.auth.plugin.nacos.token.cache.enable=false（Nacos 默认值）。
   - 同一安装目录以不同 server.port 起的多个实例只识别为一个，多实例请使用各自的安装目录。
   - 仪表盘不展示"内存使用率"：Nacos 2.2.x 的 operator/metrics 用整型除法计算该值，恒为 100%，无参考意义。
