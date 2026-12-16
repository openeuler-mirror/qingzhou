# 自动发现

轻舟应用用于管理目标软件，实施时两者通常独立部署，应用需要等待目标软件就绪后再工作。为此应用可在 `META-INF/MANIFEST.MF` 中配置 `Qingzhou-Detection-*`，由引擎每 5 秒探测一次：所有命中的安装目录各启动一个应用 bundle 实例（应用 code 追加 `[序号]`，`AppContext.getDetectedPath()` 返回各自目录）；全部未命中时启动一个占位实例，只注册应用元数据（不执行 `QingzhouApp.start` 与 `ModelBase.start`），应用仍正常注册，命中后自动切换为真实实例，无需人工干预。未启用时应用按常规方式随轻舟启动。

应用清单只声明**身份判据与自身收编范围**（怎么认出我、收编什么）；找不找、去哪找、多久找由**平台侧系统属性**统一控制，见「平台侧探测策略」。

## 配置方式

在 Maven 项目的 `pom.xml` 中通过 `maven-jar-plugin` 的 `manifestEntries` 注入，打包时写入 `META-INF/MANIFEST.MF`：

```xml
<plugin>
    <artifactId>maven-jar-plugin</artifactId>
    <configuration>
        <archive>
            <manifestEntries>
                <Qingzhou-Detection-Enabled>true</Qingzhou-Detection-Enabled>
                <Qingzhou-Detection-Feature-Files>bin/startup.sh,conf/config.xml</Qingzhou-Detection-Feature-Files>
                <Qingzhou-Detection-Env-Vars>DEMO_HOME</Qingzhou-Detection-Env-Vars>
                <Qingzhou-Detection-Process-Keywords>com.example.demo.Server,demo.jar</Qingzhou-Detection-Process-Keywords>
                <Qingzhou-Detection-Process-Home-Regex>-Ddemo\.home=(?:"([^"]+)"|(\S+))</Qingzhou-Detection-Process-Home-Regex>
            </manifestEntries>
        </archive>
    </configuration>
</plugin>
```

### 示例：Tomcat

```xml
<manifestEntries>
    <Qingzhou-Detection-Enabled>true</Qingzhou-Detection-Enabled>
    <Qingzhou-Detection-Feature-Files>bin/catalina.sh,bin/catalina.bat,conf/server.xml
    </Qingzhou-Detection-Feature-Files>
    <Qingzhou-Detection-Env-Vars>CATALINA_HOME,TOMCAT_HOME</Qingzhou-Detection-Env-Vars>
    <Qingzhou-Detection-Process-Keywords>org.apache.catalina.startup.Bootstrap,bootstrap.jar
    </Qingzhou-Detection-Process-Keywords>
    <Qingzhou-Detection-Process-Home-Regex>-Dcatalina\.home=(?:"([^"]+)"|(\S+))</Qingzhou-Detection-Process-Home-Regex>
</manifestEntries>
```

Tomcat 以 `java -Dcatalina.home=... org.apache.catalina.startup.Bootstrap` 启动，关键字前缀是 JDK 路径而非安装目录，因此用 `Process-Home-Regex` 从 `-Dcatalina.home=` 提取安装目录。Windows 下该值常被双引号包裹且路径可能含空格，故用“引号内路径 + 无空格路径”两个候选捕获组，引擎取第一个非空捕获组并剥离成对引号。

## 参数详解

清单项声明应用身份判据与自身收编范围：总闸决定是否探测，数据项声明"找到的目录/进程长什么样、哪些不收编"。键名按**声明的数据**命名，不带引擎内部实现分层。扫描根、来源开关与周期属平台策略，不在清单中配置。

**通用开关**

| 参数                           | 必填 | 默认值     | 说明                       |
|------------------------------|----|---------|--------------------------|
| `Qingzhou-Detection-Enabled` | 否  | `false` | 是否启用自动发现。未启用时后续参数全部无效。   |

**目录探测：特征文件与三路候选来源**

| 参数名                                     | 必填 | 默认值 | 说明                                                                                                                                                                     |
|-----------------------------------------|----|-----|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `Qingzhou-Detection-Feature-Files`      | 是  | -   | 特征文件列表，逗号分隔，相对候选安装目录的**相对路径**；命中任一即收集该候选目录，返回全部命中目录。为空则永不命中。每个命中目录各启动一个应用实例，应用通过 `AppContext.getDetectedPath()` 获取对应目录。                                                |
| `Qingzhou-Detection-Env-Vars`           | 否  | -   | 环境变量名列表，逗号分隔。变量值**直接作为**安装目录（不再下钻子目录），如 `JAVA_HOME`、`M2_HOME`。                                                                                                    |
| `Qingzhou-Detection-Process-Keywords`   | 否  | -   | 命令行关键字列表，逗号分隔，大小写不敏感匹配。关键字既是目标进程的**身份**（配了就须命中，否则不产出候选），也是入口锚点：取所有关键字中**最靠左**的出现位置之前的命令行片段作为候选安装目录（位于行首则无前缀可用）。三路来源并存，不因某一路命中而跳过另两路。对于以 `java -D... MainClass` 启动的 JVM 进程，关键字前缀通常是 JDK 路径而非目标安装目录，须配合 `Process-Home-Regex` 提取。该路命中时同时给出命中进程的 PID，可经 `getDetectedPid()` 读取。 |
| `Qingzhou-Detection-Process-Home-Regex` | 否  | -   | 从命中进程的命令行提取安装目录的**正则表达式**，须含捕获组；可写多个候选捕获组，引擎取第一个非空组并剥离首尾成对引号。配了则优先用捕获组取值，取不到再退回关键字前缀；可单独使用——未配 `Process-Keywords` 时对全部进程逐一尝试，配了则只在关键字命中的进程上尝试。用于 JVM 进程从 `-Dxxx.home=` / `-Dxxx.base=` 等系统属性中定位安装目录，如 Tomcat 配 `-Dcatalina\.home=(?:"([^"]+)"|(\S+))`。                   |

**进程产物探测：Spring Boot 可执行包**

| 参数名                                          | 必填 | 默认值     | 说明                                                                                                                                       |
|----------------------------------------------|----|---------|------------------------------------------------------------------------------------------------------------------------------------------|
| `Qingzhou-Detection-Process-Jar-SpringBoot`  | 否  | `false` | 设为 `true` 启用进程产物探测：扫描 `java -jar` 进程，读 jar 的 manifest 确认是 Spring Boot，命中即启动实例（不走 `Feature-Files`）。应用通过 `AppContext.getDetectedPid()` 取目标进程 PID 做 attach 监视。详见下文。 |
| `Qingzhou-Detection-Process-Jar-SpringBoot-Exclude` | 否 | - | 不收编为 Spring Boot 实例的 jar 文件名清单（逗号分隔，写文件名的前缀或全名，不含路径）。应用声明自身收编范围：中间件自身也是 Spring Boot 打包时让位给专用应用；写中间件产物名而非产品名，避免误伤用户自己的服务；配了路径分隔符会在应用加载时直接报错。只约束 Spring Boot 模式，jar 内容模式不受影响。 |

**平台侧探测策略（系统属性，对所有启用探测的应用生效）**

| 系统属性                                     | 默认值                         | 说明                                                                                     |
|------------------------------------------|-----------------------------|----------------------------------------------------------------------------------------|
| `qingzhou.detect.interval`                 | `5`                         | 探测周期（秒），所有应用共用同一拍                                                                      |
| `qingzhou.detect.dir_scan_enabled`         | `true`                      | 扫描根来源开关：是否枚举扫描根及其一级子目录                                                               |
| `qingzhou.detect.process_scan_enabled`     | `true`                      | 进程类来源开关：进程命令行与 Spring Boot 产物两路候选是否参与                                                   |
| `qingzhou.detect.scan_roots`               | `user.home,/usr/local,/opt` | 扫描根列表，逗号分隔，仅扫描根目录及其一级子目录。整项等于 `user.home` 时替换为当前用户主目录（不做字符串内嵌替换）                          |

经实例 `conf/qingzhou.properties` 的 `jvm.arg` 以 `-D` 注入，重启生效。应用开发时不配置这些项；目标软件装在默认扫描根之外时，由部署方增补 `qingzhou.detect.scan_roots`。

## 进程产物探测：Spring Boot

Spring Boot 应用通常以 `java -jar app.war` 启动，没有传统安装目录与特征文件，前三路来源无法识别。启用进程产物探测：

```xml
<manifestEntries>
    <Qingzhou-Detection-Enabled>true</Qingzhou-Detection-Enabled>
    <Qingzhou-Detection-Process-Jar-SpringBoot>true</Qingzhou-Detection-Process-Jar-SpringBoot>
</manifestEntries>
```

引擎每拍按以下规则发现 Spring Boot 实例：

1. 命令行含 `-jar <path>` 的进程作为候选；
2. 相对路径按目标进程的工作目录解析为绝对路径（Linux 读 `/proc/<pid>/cwd`，macOS 用 `lsof`）；
3. 读该 jar/war 的 `META-INF/MANIFEST.MF`，含 `Spring-Boot-Version` 或 `Main-Class` 以 `org.springframework.boot.loader.` 开头即确认（Spring Boot 打包插件写入的强指纹）；
4. 命中即启动一个应用实例，**不经过 `Feature-Files` 校验**（产物是 jar 而非安装目录）。

实例 key 为 jar 的规范路径：进程重启后路径不变、仅 PID 变化，应用实例不重装。应用在运行期通过 `getDetectedPid()` 取 PID——每次调用实时读取，进程重启后自动拿到新 PID，再以 attach 方式监视目标 JVM：

```java
public class MyApp implements QingzhouApp {
    @Override
    public void start(AppContext context) {
        String jarPath = context.getDetectedPath(); // jar 规范路径
        Long pid = context.getDetectedPid();        // 目标进程 PID，未发现为 null
        if (pid != null) {
            // 按 pid attach 监视目标 JVM
        }
    }
}
```

限制：仅支持以 `-jar` 方式启动的 Spring Boot（`java -cp ... JarLauncher` 等开发模式不识别）；同一 jar 同时跑多个进程只取其一（不支持同 jar 多实例）；Windows 下当前进程扫描只拿得到可执行文件路径、没有完整命令行，故 Spring Boot 发现与 `Process-Keywords` 来源在 Windows 上均不可用；发现阶段不 attach（零侵入），仅监视阶段 attach，目标 JVM 若禁用 attach 机制则无法监视。

## 探测流程

扫描根来源（2）受平台开关 `qingzhou.detect.dir_scan_enabled` 控制，进程类来源（3、5）受 `qingzhou.detect.process_scan_enabled` 控制，关闭的来源当拍不参与；环境变量来源（1）读显式配置，不受开关约束。

1. `Env-Vars`：变量值即候选目录。
2. 扫描根（平台属性 `qingzhou.detect.scan_roots`）：根目录及其一级子目录作为候选目录。
3. `Process-Keywords`：从运行中的进程命令行提取候选目录（Windows 用 PowerShell WMI 取 `ProcessId + CommandLine`，其他平台用 `ps -ww -e -o pid=,args=`）。配了关键字即须命中，命中后若配置了 `Process-Home-Regex` 则用其捕获组取目录，否则取关键字之前的命令行片段；该路同时带出命中进程的 PID。
4. 以上每个候选目录按 `Feature-Files` 校验，命中任一特征文件即收集；同一目录多路命中时取带 PID 的那条。
5. `Process-Jar-SpringBoot`（需 `Qingzhou-Detection-Process-Jar-SpringBoot=true`）：进程产物一路，独立于 `Feature-Files`，命中的 jar 路径直接收集，并记录对应进程 PID。
6. 探测返回全部命中路径，逐个启动应用实例；来自进程命令行与进程产物一路的实例额外注入 PID，供 `getDetectedPid()` 读取。
7. 全部未命中时启动一个占位实例，只注册应用元数据（不执行 `QingzhouApp.start` 与 `ModelBase.start`），任何动作返回"未探测到"；命中后自动切换为真实实例。

## 获取探测结果

```java
public class MyApp implements QingzhouApp {
    @Override
    public void start(AppContext context) {
        // 探测型应用只在命中后启动，此处 detectedPath 即命中的安装/产物路径
        String detectedPath = context.getDetectedPath();
        // 执行初始化逻辑
    }
}
```

## 最佳实践

1. **特征文件选择**：选择安装目录下**唯一且稳定**的文件，如 `bin/startup.sh`、`lib/core.jar`。
2. **环境变量优先**：对通过环境变量安装的软件（JDK、Maven 等）优先配置 `Env-Vars`，可显著提高探测效率。
3. **扫描根按需增补**：扫描根由平台属性 `qingzhou.detect.scan_roots` 配置，默认 `user.home`、`/usr/local`、`/opt`；目标软件装在别处时由部署方增补，避免过深过广的扫描根。
4. **进程关键字精确**：`Process-Keywords` 取的是命令行中的路径片段，应使用安装目录内可识别的稳定片段，避免用过于宽泛的单词。
5. **跨平台适配**：通过多个特征文件（如 `bin/catalina.sh`、`bin/catalina.bat`）支持多平台部署。
