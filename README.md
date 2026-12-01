# 湾岸 6RR 自定义服务器（Docker）

湾岸 app（`dev.wm6rport`）设置里的「联网服务器」可以填一台自定义服务器。这个镜像就是那台服务器：开卡、存档、剧情、计时赛、分身对战、线上活动、改卡和上传本机存档都由它提供，多部手机共用同一家「店」，分身对战时互相能搜到对方的车。设计和实测见 `docs/wm6r/w9-remote-server.md`。

## 镜像里没有什么

- **没有游戏的任何内容**。服务器用到的游戏协议定义，容器第一次启动时从你挂载的、你自己的 `wmn6r.exe`（3.05.03 JPN）提取并编译，结果缓存在数据卷里；exe 版本不对时会报错退出。默认幽灵、活动奖励、改卡的物品清单也都在运行时从这份游戏里读。
- **没有证书**。每次部署第一次启动时生成自己的证书（`/data/pki`），启动日志打印它的 SHA-256 指纹。

## 部署

1. 镜像：直接用发布的 `ghcr.io/evamark6/wm6r-server:latest`（amd64、arm64；按日期另有标签，例如 `2026.12.01`）。或者自己构建（在有本仓库和自己游戏的机器上）：`scripts/wm6r/build-server-image.sh [标签]`。连不上 `archive.ubuntu.com` 时加 `--build-arg APT_MIRROR=<Ubuntu 主源的镜像>`（例如 `http://mirrors.tuna.tsinghua.edu.cn/ubuntu`；26.04 的 arm64 也在主源里，一个地址两种架构都能用）。同时构建两种架构并推送：`scripts/wm6r/build-server-image.sh ghcr.io/<用户名>/wm6r-server:latest -t ghcr.io/<用户名>/wm6r-server:<日期> --platform linux/amd64,linux/arm64 --push`。
2. 在服务器上放好你的游戏目录（只需要 `wmn6r.exe`、`data/ghost/`、`data_jp/msgdb/` 等，整份也可以），改 `compose.yaml` 里的路径，然后 `docker compose up -d`。或者：

   ```
   docker run -d --name wm6r-server --restart unless-stopped \
     -p 18080:18080 -p 10082:10082 -p 9002:9002 \
     -v /path/to/game:/game:ro -v wm6r-data:/data ghcr.io/evamark6/wm6r-server:latest
   ```

3. 第一次启动约 1 分钟（生成证书、编译协议）。`docker logs wm6r-server` 里有：
   - `wm6r-server: certificate AB:CD:…`：证书指纹，记下来；
   - `game: listening on 0.0.0.0:9002` 等三个端口；
   - `wm6rserver: started, … events on a calendar, the app's calls (uploads too)`。
4. 防火墙放行 TCP 18080、10082、9002。

## 手机上

app 主界面 → 设置 →「联网服务器」→ 填服务器的 IP 或域名（只支持 IPv4）→ app 显示服务器证书的指纹，和日志里的一致再点「信任」。之后联网开局都连这台服务器。

- 「上传本机存档」：把手机内置服务器里这张卡的存档（连幽灵轨迹）传上去；服务器上已有这张卡的存档时会先问是否覆盖。车号由服务器重新分配，上一台服务器的活动成绩不带过去。
- 「改卡」：改的是这张卡在服务器上的存档，只能改自己的卡。
- 换回「内置」时，手机自己的存档原样还在。

服务器重新部署、证书变了以后，app 会拒绝连接并提示，需要在设置里重新填一次地址、核对新指纹。

## 环境变量

| 变量 | 默认 | 说明 |
|--|--|--|
| `WM6R_EVENT_STAGE_DAYS` | 7 | 活动每个进行中的阶段（资格赛、正赛每期、远征、甲子园每轮、一张宾果卡）的天数 |
| `WM6R_EVENT_CLOSING_DAYS` | 2 | 结果发表、后续活动的天数 |
| `WM6R_IMPORT` | 1 | 设为 0 时不接受上传存档 |
| `WM6R_EVENTS` | calendar | `progress` 改回「打完一个阶段就推进」（只适合一个人用） |
| `JAVA_OPTS` | | 传给 JVM，例如 `-Xmx256m` |

## 安全

- 卡号（20 位访问码 + 32 位芯片号，app 第一次使用时随机生成）就是存档的唯一凭据；知道服务器地址的人都能开新卡。只给朋友用时，建议只在 VPN（WireGuard、Tailscale 等）里开放这三个端口。
- ALL.Net（18080）是明文 HTTP；游戏自己的 HTTPS 是 TLS 1.2 + ECDHE，但证书是 RSA-1024（和游戏的根证书同名，游戏只信任这种），只够保护游戏数据。
- 服务器对每个请求限制大小（头部 16 KB、正文 1 MB）、30 秒超时，每个端口最多 64 个连接。

## 备份和升级

数据都在 `/data`（`players/`、`ghosts/`、`events.pb`、`pki/`、`cache/`）。升级镜像后直接重建容器；协议缓存按游戏版本的哈希命名，版本不变就继续用。

## 许可与来源

- 本仓库以 **AGPL-3.0** 发布（`LICENSE`）。通过网络使用这台服务器的人，有权拿到对应的源码。
- 部分逻辑参考或移植自社区服务器，具体位置在代码注释里写明：Bayshore（AGPL-3.0，湾岸 6RR 的服务器：对手的匝道和路线表、新车的默认值等）、windowsarcadeloader 的 `billing.rs`（GPL-3.0）、ARTEMiS（WTFPL）。
- 不含任何游戏数据：游戏的协议定义、默认幽灵、活动奖励、改卡的物品清单，都在运行时从部署者自己的游戏读取。
- 「湾岸ミッドナイト MAXIMUM TUNE」等名称以及游戏本身的权利属于各自的所有者，本项目和它们没有关系。

## 自己编译

需要 JDK 17 和你自己的游戏（3.05.03 JPN）：

```
export WM6R_EXE=/path/to/game/wmn6r.exe
cd android && ./gradlew :wm6rserver:test :wm6rserver:installDist
```

编译时 `scripts/wm6r/extract-protos.py` 从你的 `wmn6r.exe` 提取协议定义（放在 `build/wm6r-proto`，不进仓库），`scripts/wm6r/make-pki.sh` 生成一张本机的测试证书（`build/wm6r-pki`）。
