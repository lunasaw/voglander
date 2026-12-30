# 生成 P0 Mac 离线包

此页供打包人员使用。接收者只需要压缩包、摘要和[运行说明](README.md)。

以通过验收的干净构建为输入。后端目录需要 Java 17 编译结果、P0 测试类和同轮 Surefire XML。打包器仅从报告读取有序 classpath，不复制报告和本地库。前端需已有 `apps/web-antd/dist`，接口前缀为 `/api`。模拟器使用 `lunasaw/device-simulator` 的 `9e769fc38920093980753b37903e098833346e61`，构建时先生成其 web/dist，再执行下方选测。请从模拟器干净检出目录开始，避免打入陈旧的 `target/lib`。

本机需要 macOS 26 arm64、Xcode 命令行工具、JDK 17、FFmpeg（libx264）、Redis、uv，以及已缓存的托管 Python 3.11.16 和本目录锁定的 wheel。请提供已校验的本地模型文件。脚本不下载权重。

在本目录执行，以下五个变量指定各构建目录、权重和输出父目录的绝对路径。目标子目录必须不存在。

```bash
set -eu
umask 077
: "${BACKEND:?}" "${FRONTEND:?}" "${SIMULATOR:?}" "${MODEL:?}" "${OUT:?}"
(cd "$SIMULATOR" && mvn -o -B -Dmaven.compiler.release=17 -Dtest=SourceCatalogTest,DeviceMaterialSnapshotTest package)
PY="$(uv python find --managed-python --offline 3.11.16)"
name=Voglander-P0-macOS-arm64
"$PY" -B assemble.py --backend "$BACKEND" --frontend "$FRONTEND" \
  --simulator "$SIMULATOR" --model "$MODEL" --dest "$OUT/$name"
cd "$OUT"
env -i PATH=/usr/bin:/bin "./$name/Check.command"
COPYFILE_DISABLE=1 tar -czf "$name.tar.gz" "$name"
shasum -a 256 "$name.tar.gz" >"$name.tar.gz.sha256"
```

模拟器已提交 `src/main/resources/media/vision/`，正常打包不需重新生成。若升级原插件，用装有 Pillow 和 NumPy 的 Python 3.11 执行 `python -B materials.py 新目录 bus.jpg coffee.jpg`，从原插件生成两组五机位、三路机器人、两路几何样例并复制天眼回放。工具拒绝摘要不同的人员检测输入。替换前按 ID、时长、摘要核对并重跑模拟器定向检查。
