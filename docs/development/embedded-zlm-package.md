# 内置 ZLM 安装包流程

本流程为 Voglander macOS Apple Silicon 安装包构建并验收 ZLMediaKit `MediaServer`。仓库默认保存与发布清单匹配的 macOS ARM64 二进制，因此普通 Maven 构建也会生成包含内置 ZLM 的安装包。构建输入的 SHA-256 必须匹配 [`release.properties`](../../voglander-web/src/main/resources/embedded-zlm/macos-arm64/release.properties)。

## 固定构建输入

当前包只支持 `macos-arm64`。默认输入位于 `voglander-web/src/main/resources/embedded-zlm/macos-arm64/MediaServer`，也可以用 `GB_ZLM_BINARY` 临时替换输入。构建前核对摘要。

```sh
cd /path/to/voglander
export GB_ZLM_BINARY=/path/to/MediaServer # 可选
expected="$(sed -n 's/^zlm\.macos\.arm64\.sha256=//p' \
  voglander-web/src/main/resources/embedded-zlm/macos-arm64/release.properties)"
binary="${GB_ZLM_BINARY:-voglander-web/src/main/resources/embedded-zlm/macos-arm64/MediaServer}"
actual="$(shasum -a 256 "$binary" | awk '{print $1}')"
test "$actual" = "$expected"
```

## 可复现构建

脚本从当前提交创建临时源码树，启用 `embedded-zlm` Maven profile，校验输入二进制，构建后再次校验 JAR 内的 `MediaServer`，并执行 SIP bundle 离线检查。目标文件必须不存在，避免覆盖已有候选包。

```sh
mkdir -p "$HOME/tmp/voglander-gb"
output="$HOME/tmp/voglander-gb/voglander-embedded-zlm.jar"
bash scripts/build-gb-local.sh "$output"
```

也可以直接调用 Maven profile 生成工作树内的包。

```sh
mvn -B -pl voglander-web -am \
  -DskipTests -Dgpg.skip=true \
  -Dmaven.compiler.source=17 -Dmaven.compiler.target=17 package
```

工作树内的产物位于 `voglander-web/target/embedded/voglander.jar`。脚本生成的候选包位于传入的 `output` 路径。两者都必须包含以下条目。

```text
BOOT-INF/classes/embedded-zlm/macos-arm64/MediaServer
```

包内摘要复核可以使用以下命令。

```sh
jar="$HOME/tmp/voglander-gb/voglander-embedded-zlm.jar"
unzip -p "$jar" \
  BOOT-INF/classes/embedded-zlm/macos-arm64/MediaServer \
  | shasum -a 256
```

## 运行验收

使用候选包启动 Voglander 后，先登录取得管理员 token。支持的 Apple 芯片 Mac 在开启 ZLM 与 Hook 且未保存开关时会自动启动内置节点。轮询读取接口，直到 `state=RUNNING` 且 `reason` 为空。站点已手动关闭时会保留选择。仅需重新启用时才执行下面的 PUT，先将 `VERSION` 设为读取结果中的 `version`，再轮询状态。

```sh
curl -sS -H "Authorization: Bearer $TOKEN" \
  http://127.0.0.1:19818/business-settings/embedded-zlm

# 可选，仅当管理员决定重新启用时执行
curl -sS -X PUT \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  --data '{"enabled":true,"expectedVersion":'"${VERSION:?请先读取当前版本}"'}' \
  http://127.0.0.1:19818/business-settings/embedded-zlm

curl -sS -H "Authorization: Bearer $TOKEN" \
  http://127.0.0.1:19818/business-settings/embedded-zlm
```

确认内置进程实际监听 `28082`、`28554`、`21935`、`21000`、`28000`，再通过后端直连和前端 `/api` 代理分别请求监控总览与趋势快照。`/analytics` 页面应显示系统监控卡片、来源状态和趋势采样点。

## 本次验收记录

- 环境为 macOS 26.1、Apple Silicon
- 输入 `MediaServer` SHA-256 为 `af07cbf6426eac8350b25e0a5641dea31745bc3042268d3e7881d33e5e377a9b`
- `scripts/build-gb-local.sh` 构建成功，并通过包内二进制和 SIP bundle 校验
- JAR 内 `MediaServer` 为 19,656,520 字节，摘要与发布清单一致
- 后端监听 `19818`，前端监听 `19666`
- 内置 ZLM 状态为 `RUNNING`，上述五组端口均已监听
- 监控总览直连、前端代理、趋势快照直连和前端代理均返回 HTTP 200
- `/analytics` 浏览器页面实际渲染出新鲜指标、来源状态和趋势数据
- `MonitoringControllerTest` 通过 4/4

默认构建会校验并打包仓库内的 19 MB 平台二进制。若使用 `GB_ZLM_BINARY` 覆盖输入，仍必须匹配发布清单，否则构建会直接失败。
