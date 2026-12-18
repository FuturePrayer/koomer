# Koomer SOCKS5 代理服务器

Koomer 是一个基于 Netty 的 SOCKS5 代理服务器。

## 1.2.1 版功能特性

- 支持 `CONNECT`（主动建立 TCP 连接）、`BIND`（等待 TCP 对端接入）和 `UDP ASSOCIATE`（UDP 转发）。
- 仅支持无认证和用户名/密码认证。方法协商、可选认证和命令请求共用 10 秒握手总超时。
- TCP 转发支持半关闭和背压。一端停止发送后仍可接收数据，写入受阻时会暂停读取另一端的数据。
- 支持 IPv4、IPv6 和域名，使用异步 DNS 解析域名。
- 支持认证失败自动封禁来源 IP 和日志记录。

## 技术栈

- Java25
- Netty4
- Picocli
- Logback
- Maven

## 项目结构

```
koomer/
├── koomer-core/     # 核心功能模块
│   └── handler/     # SOCKS5协议处理相关类
└── koomer-server/   # 服务启动模块
```

核心组件：

- `Socks5InitialRequestHandler`: 处理SOCKS5初始握手请求
- `Socks5PasswordAuthRequestHandler`: 处理SOCKS5密码认证请求
- `Socks5CommandRequestHandler` 处理 `CONNECT`、`BIND` 和 `UDP ASSOCIATE` 命令请求
- `Socks5UdpServerHandler`: 处理UDP数据转发
- `RelayHandler`: 在客户端和目标服务器之间转发数据
- `LoginAttemptService`: 登录尝试跟踪与IP封禁服务

## 快速开始

### 环境要求

- JDK 25 或更高版本
- Maven 3.6 或更高版本

### 构建项目

```bash
# 克隆项目
git clone <项目地址>

# 进入项目目录
cd koomer

# 编译和打包
mvn clean package
```

### 使用 Java 启动

```bash
# 运行打包后的jar文件
java -jar koomer-server/target/koomer-server.jar [-l 0.0.0.0] [-p 10808]

# 启用身份验证及IP封禁策略
java -jar koomer-server/target/koomer-server.jar -a -u myusername -w changeit --max-attempts 5 --auth-window 300 --ban-duration 600

# 查看版本，输出 koomer 1.2.1
java -jar koomer-server/target/koomer-server.jar --version

# 查看帮助
java -jar koomer-server/target/koomer-server.jar --help
```

| 参数             | 简写   | 参数示例       | 描述                                               |
|----------------|------|------------|--------------------------------------------------|
| --host         | -l   | 0.0.0.0    | 指定监听地址，默认绑定 `::0`（同时监听IPv4和IPv6）。                |
| --port         | -p   | 10808      | 监听端口，默认监听端口为 `10808`。                            |
| --enable-auth  | -a   | 无参数        | 启用身份验证功能，默认关闭。                                   |
| --username     | -u   | myusername | 身份验证用户名，默认为空，未启用身份验证功能时自动忽略。                     |
| --password     | -w   | changeit   | 身份验证密码，默认为空，未启用身份验证功能时自动忽略。                      |
| --max-attempts |      | 5          | 时间窗口内允许的最大认证失败次数，默认为 `5`。仅在开启身份验证时生效。           |
| --auth-window  |      | 300        | 统计认证失败次数的时间窗口（秒），默认为 `300`（5分钟）。仅在开启身份验证时生效。    |
| --ban-duration |      | 600        | 认证失败次数超限后的IP封禁时长（秒），默认为 `600`（10分钟）。仅在开启身份验证时生效。 |
| --help         | -h   |            | 显示帮助信息并退出。                                       |
| --version      | -V   |            | 显示版本信息并退出。                                       |

### IP 小黑屋功能

当启用身份验证（`-a`）时，系统会自动启用 IP 封禁策略：

- 在指定的时间窗口（`--auth-window`，默认5分钟）内，如果某个来源IP的认证失败次数达到阈值（`--max-attempts`，默认5次），该IP将被封禁。
- 被封禁的IP在封禁时长（`--ban-duration`，默认10分钟）内无法建立任何新连接，所有连接请求将被直接拒绝。
- 封禁到期后自动解除，失败计数重置。
- 认证成功会清除该IP之前的失败记录。

### 使用 Docker 启动

以下示例适用于 Linux。默认关闭认证，示例仅监听本机。如需远程访问，请配置认证和防火墙，并按需更改监听地址。

```bash
docker run -d --name koomer --network host --restart always swr.cn-east-3.myhuaweicloud.com/suhoan/koomer:1.2.1 -l 127.0.0.1
```

从 1.2.1 起，镜像使用 Java 和 JAR 的绝对路径，覆盖 `PATH` 或工作目录也能启动。升级时请保留原有网络、认证参数和挂载，使用新镜像重新创建容器。`docker restart` 会沿用旧容器的镜像和配置。若在管理面板或 Compose 中手动指定了 `entrypoint`，请恢复镜像默认入口，并确认挂载没有遮住 `/opt/java/openjdk` 或 `/app/koomer-server.jar`。

### 使用代理

配置您的应用程序或系统使用 SOCKS5 代理：

- 代理地址: localhost
- 代理端口: 10808

### 使用 BIND 等待入站 TCP 连接

客户端在 `BIND` 请求中指定预期对端的 IP 或域名以及源端口。禁止使用 `0.0.0.0`、`::` 等通配 IP。请求端口非零时，对端源端口必须与之相同。填 `0` 则允许任意源端口。

1. **第一次应答返回监听地址。** 代理在 TCP 控制连接的本地 IP 上动态分配监听端口，通过 `BND.ADDR` 和 `BND.PORT` 返回地址和端口。客户端将其告知对端，并保持控制连接。
2. **第二次应答返回连接结果。** 代理最多等待 60 秒，只接受首个源 IP 和源端口均符合要求的对端。源 IP 必须匹配请求的目标 IP 或目标域名解析出的某个 IP。匹配成功后，代理返回对端的实际 IP 和端口，开始双向转发。超时则返回失败应答。

使用 Docker 或 NAT 时，请确保对端能访问第一次应答返回的地址和动态 TCP 端口。仅映射 `10808/tcp` 无法覆盖该端口。

### 使用 UDP 代理

客户端需要支持 SOCKS5 `UDP ASSOCIATE`。先连接 TCP 控制端口（默认 `10808`），再向握手响应中 `BND.ADDR` 和 `BND.PORT` 指定的地址发送带 SOCKS5 头的 UDP 数据报。使用期间保持 TCP 连接，断开后对应的 UDP 端口会释放。

- 每个关联分配一个动态 UDP 端口。客户端尚不清楚自己的 UDP 地址时可在握手中填写 `0.0.0.0:0`。首个合法请求的源 IP 必须与 TCP 对端一致，后续沿用同一个 UDP 源端口。网络切换导致源地址或端口改变时，请重新建立关联。
- 支持 IPv4、IPv6 和域名目标。仅转发 `FRAG=0` 的完整数据报。每个关联最多同时等待 64 个域名解析结果，每包最多等待 5 秒。回包来源须匹配最近成功发送过的 1024 个目标 IP 和端口之一。
- 若 TCP 可用而 UDP 超时，先检查客户端能否访问握手返回的地址和动态端口，再检查防火墙与 NAT 映射。Linux 上可使用上面的 Docker `--network host` 示例。桥接网络下仅映射 `10808/tcp` 和 `10808/udp` 无法覆盖动态中继端口。

下面的 HTTPS `curl` 示例仅验证 TCP。开发时可运行 `mvn -pl koomer-server -am test`，用本机回环套接字验证 UDP 握手、双向转发和端口释放。

## 使用示例

启动服务后，您可以使用任何支持 SOCKS5 协议的客户端进行连接：

1. 浏览器代理设置
2. curl 命令:
   ```bash
   curl --socks5 localhost:10808 https://www.suhoan.cn
   ```


3. 其他支持 SOCKS5 的应用程序

## GitHub Actions 自动发布

`.github/workflows/release.yml` 使用 JDK 25 打包并检查 JAR，再构建一次 Docker 镜像。工作流通过默认入口运行 `--version`，分别验证默认环境和清空 `PATH`、更改工作目录后的环境。两次版本检查都通过后，工作流将同一镜像推送到 GHCR 和已配置的自定义仓库。两个仓库的版本号标签都推送成功后才更新 `latest`。镜像推送成功后，工作流将 `koomer-server.jar` 和 `koomer-server.jar.sha256` 上传到 GitHub Releases。

### 镜像仓库配置

GHCR 使用 GitHub 自动提供的 `GITHUB_TOKEN`。镜像名取自小写的 GitHub 仓库路径，例如 `ghcr.io/futureprayer/koomer`。工作流已声明 `packages: write` 和 `contents: write` 权限。若 GHCR 已有同名包，请确认该仓库有写入权限。

如需同时推送到自定义仓库，在 **Settings → Secrets and variables → Actions** 中添加以下配置。

| 类型 | 名称 | 用途 |
| --- | --- | --- |
| Variable | `DOCKER_IMAGE` | 完整镜像名，省略协议和标签，例如 `swr.cn-east-3.myhuaweicloud.com/suhoan/koomer` |
| Secret | `DOCKER_USERNAME` | 自定义仓库的用户名 |
| Secret | `DOCKER_PASSWORD` | 具有推送权限的密码或访问令牌 |

留空或删除 `DOCKER_IMAGE` 即可仅发布到 GHCR。

### 发布新版本

更新根 `pom.xml` 的项目版本、两个子模块的父版本和 `App.java` 中的命令行版本。提交并推送代码后，推送与版本号一致的 Git 标签。以 `1.2.1` 为例，工作流接受 `v1.2.1` 或 `1.2.1`，二选一即可。

```bash
git tag v1.2.1
git push origin v1.2.1
```

也可以在 **Actions → Release → Run workflow** 中手动发布。选择分支时，工作流使用 `v` 加项目版本作为发布标签。下载两个发布附件后，在同一目录运行 `sha256sum -c koomer-server.jar.sha256` 即可校验 JAR。

## 开发说明

### 模块说明

- **koomer-core**: 包含 SOCKS5 协议的核心实现
- **koomer-server**: 服务启动和主应用程序入口

### 主要类说明

- `Socks5ProxyServer`: 主服务器类，负责启动 SOCKS5 代理服务
- `App`: 应用程序入口点，基于 Picocli 实现命令行参数解析
- `LoginAttemptService`: 登录尝试跟踪服务，负责统计失败次数和管理IP封禁
- 各种 Handler 类负责处理 SOCKS5 协议的不同阶段

## 许可证

[MIT](LICENSE)

## 贡献

欢迎提交 Issue 和 Pull Request 来改进这个项目。