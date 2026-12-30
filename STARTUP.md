# Voglander 后端独立启动

本页从 `voglander` 仓库根目录启动一个本机站点，适用于新机器。准备 JDK 17、Maven 3.9+、Redis、Bash 和 OpenSSL。要复现人员检测，还需要 Apple 芯片 Mac、FFmpeg、支持 MPS 的 Python 环境和已核验的模型。无需运行 Docker Compose。

## 启动顺序

每个仓库在自己的终端里运行。只看登录和管理页面时，完成前两步即可。

| 顺序 | 启动内容 | 本机入口 |
| --- | --- | --- |
| 1 | Redis 与本仓库后端 | Redis `6379/0`，HTTP `19818`，SIP 服务端 `19060`、客户端 `19061` |
| 2 | [管理端 web-antd](https://github.com/lunasaw/voglander-vben-frontend/blob/dev/STARTUP.md) | `http://127.0.0.1:19666`，代理到 `19818` |
| 3 | [设备模拟器](https://github.com/lunasaw/device-simulator/blob/dev/STARTUP.md) | `http://127.0.0.1:19090`，国标上级指向 `127.0.0.1:19060` |
| 4 | 按需启用人员检测 | 后端按需拉起本机 worker，使用 Unix socket |

[SIP](https://github.com/lunasaw/gb28181-proxy/blob/dev/STARTUP.md)、[ZLM Starter](https://github.com/lunasaw/zlm-spring-boot-starter/blob/dev/STARTUP.md) 和 [ONVIF](https://github.com/lunasaw/Onvif-Proxy/blob/dev/STARTUP.md) 由 Maven 引入。只使用已发布依赖时不用启动三个 SDK 工程。ONVIF 独立测试服务另选。

## 1. 编译与 Redis

在仓库根目录执行。命令只编译应用，跳过测试。内置媒体引擎面向 macOS arm64，详见[内置 ZLM 说明](docs/development/embedded-zlm-package.md)。

```bash
java -version
mvn -version
mvn -B -pl voglander-web -am -Pembedded-zlm -DskipTests -Dgpg.skip=true -Dmaven.compiler.release=17 package
test -s voglander-web/target/embedded/voglander.jar
redis-cli -h 127.0.0.1 -p 6379 ping
```

预期返回 `PONG`。新开发机没有 Redis 进程时，在单独终端运行 `redis-server --bind 127.0.0.1 --port 6379` 并保持运行。已有站点沿用自己的 Redis 参数，避免共用其他环境的数据。

## 2. 首次启动新站点

**已有站点跳过这一节。** 下方使用独立的 `$HOME/.voglander/local-dev` 存放库、设置和凭据，和仓库目录中的 `app.db` 相互独立。只执行一次，保留随机密钥。先在密码管理器生成并保存至少 16 位的管理员口令，在 Bash 提示时输入。

```bash
(
  set -eu
  umask 077
  SITE="$HOME/.voglander/local-dev"
  mkdir -p "$HOME/.voglander"
  mkdir -m 700 "$SITE"
  openssl rand -hex 32 > "$SITE/jwt-secret"
  openssl rand -hex 32 > "$SITE/zlm-secret"
  while true; do
    read -r -s -p '初始管理员口令 ' admin
    printf '\n'
    if test "${#admin}" -ge 16; then break; fi
    echo '口令至少 16 位，请重新输入。' >&2
  done
  printf '%s' "$admin" > "$SITE/admin-password"
)
```

## 3. 启动与再次启动

每次从本仓库根目录执行。命令显式绑定本机端口和绝对数据库路径。未传这些参数时，原生后端默认是 `8181`、SIP `5060/5061` 和工作目录下的 `app.db`。

```bash
(
  set -eu
  umask 077
  SITE="$HOME/.voglander/local-dev"
  JAR="$(pwd -P)/voglander-web/target/embedded/voglander.jar"
  test -s "$JAR"
  cd "$SITE"
  export VOG_JWT_SECRET VOG_ZLM_SECRET VOG_ADMIN_PASSWORD
  VOG_JWT_SECRET=$(cat jwt-secret)
  VOG_ZLM_SECRET=$(cat zlm-secret)
  VOG_ADMIN_PASSWORD=$(cat admin-password)
  if test -f "$HOME/.voglander/vision-p0/vision.yml"; then
    export SPRING_CONFIG_ADDITIONAL_LOCATION="file:$HOME/.voglander/vision-p0/vision.yml"
    export YOLO_OFFLINE=true PYTORCH_ENABLE_MPS_FALLBACK=0
  fi
  exec java "-Duser.home=$SITE" -jar "$JAR" \
    --spring.profiles.active=prod,repo,inte --server.address=127.0.0.1 --server.port=19818 \
    --voglander.site-id=voglander-local \
    '--voglander.bootstrap.admin-password=${VOG_ADMIN_PASSWORD}' \
    '--local.zlm.secret=${VOG_ZLM_SECRET}' \
    --local.sip.enable=true --local.sip.enable-log=false \
    --local.sip.server.ip=127.0.0.1 --local.sip.server.port=19060 --sip.server.listen-ip=127.0.0.1 \
    --local.sip.client.ip=127.0.0.1 --local.sip.client.domain=127.0.0.1 \
    --local.sip.client.port=19061 --sip.client.listen-ip=127.0.0.1 \
    --spring.data.redis.host=127.0.0.1 --spring.data.redis.port=6379 --spring.data.redis.database=0 \
    "--spring.datasource.dynamic.datasource.master.url=jdbc:sqlite:$SITE/app.db?journal_mode=WAL&busy_timeout=5000&foreign_keys=on&transaction_mode=IMMEDIATE"
)
```

另开终端执行 `curl -fsS http://127.0.0.1:19818/api/v1/health`，确认 `data.status` 为 `UP`。为 `DEGRADED` 时按 `data.components` 检查数据库、Redis 或媒体节点。停止后端按 Ctrl+C，仅关闭自己启动的 Redis。

## 4. 首次登录和机位

- 在管理端以 `admin` 和首次设置的口令登录。改密后沿用新密码。此命令不启用 Compose 离线示例，也不创建验收用的四个账号、模板授权、任务或事件。
- 在「业务设置」核对国标服务端口 `19060`、平台编码和 SIP 口令。已有设置优先。把相同信息填到模拟器的外部上级，完成注册和目录同步。不要把网页登录密码当作 SIP 口令。
- 在支持的 Mac 上启用内置 ZLM，确认 `zlm-embedded` 为 `RUNNING`，HTTP `28082`、RTSP `28554`。先核实设备在线、能点播和截图，再启动检测。启用前如使用外部 ZLM，默认 HTTP 端口为 `8082`。
- 需要人员检测时，按[单节点人员检测指南](deploy/single-site/VISION-RUNTIME.md)第 2、3 节准备 Python、worker 和模型，再重跑本页第 3 节。管理员发布模板，给操作员和复核员分别授予同一通道的使用和复核权限。首次有效帧建立基线，之后才会产生变化事件。

## 已有站点与隔离验收

原工作站使用 [gb-local.py](docs/development/gb-local-integration.md) 时，保留原仓库、原库和原有运行账号。先按[原站点库检查](deploy/single-site/VISION-RUNTIME.md#确认原站点库)核对数据，再使用原启动入口。该脚本依赖预先准备的目录。

若要复现已验收的 **ImageAccessGrant → Runtime → 事件原图**，按[本机联调说明](docs/acceptance/vision/macos-mps-yolo.md)选择 `--product`。它从另一个仓库调用模拟器的 `scripts/vision-zlm-smoke.sh`，自动使用已提交的有人、无人照片并独立启动临时数据库、Redis 和回环媒体服务。结束后停止，不会向上面的常驻站点写入账号、设备或证据。
