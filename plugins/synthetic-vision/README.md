# 合成视频分析与检索
独立学习环境功能，仅处理三路内置的程序绘制机器人流。不接收照片、外部摄像头或任意流地址，不生成真人生物特征。地图红点表示该机位在这一轮画面中检测到合成角色，不表示角色的实时位置。

## 启动
按[单站点部署](../../deploy/single-site/README.md)准备配套前后端和 `.env`。额外设置独立随机密钥 `VOG_VISION_INTERNAL_TOKEN`（例如 `openssl rand -hex 32`），不要提交到 Git。普通单站点部署不启用插件。

[设备模拟器启动说明](https://github.com/lunasaw/device-simulator/blob/dev/STARTUP.md)列出了机位素材和运行方式。北门、实验室、南厅对应 `robot-north`、`robot-studio`、`robot-south`，五机位演练分为 `route-amber-*` 和 `route-navy-*`。素材在模拟器仓库的 `src/main/resources/media/vision/`，这里的合成检索服务仍由下方 Compose 启用。

浏览器默认从 `http://127.0.0.1:8080` 进入站点。插件和主媒体节点共享容器网络，内部监听 `127.0.0.1:18889`，访问后端 `18181`、ZLM HTTP `18082`、RTMP `11935` 和 RTSP `18554`。插件自己的 `/data` 挂载 `vision-data` 卷，站点的 `/data` 使用独立的 `app-data` 卷。

这里的三路合成机位与站点首次启动时的离线设备示例相互独立。要检测真实通道上的人员变化，请使用[人员检测单节点部署](../../deploy/single-site/VISION-RUNTIME.md)。本机管理端和后端约定为 `19666 → 19818`，推理走 Unix socket，无需此插件或它的令牌。

```sh
cd deploy/single-site
docker compose -f compose.yml -f compose.vision.yml up --build -d --wait
```

登录站点管理员，左侧有三个独立页面：
- **插件管理**：启停插件、查看版本、存储后端、机位状态和近期运行事件。打开后，会持续推送和归档三路合成流。
- **在线检索**：选角色，抓取发起时在线的机位。ZLM `getSnap` 返回每路 JPEG，由 YOLO 判断、按楼层坐标标出命中摄像头；点击红点查看同一轮原始抓拍、检测框和时间。抓拍失败与未命中分开。默认选择阿特拉斯，在北门和实验室命中，南厅不命中。
- **离线检索**：输入起止时间或点击「使用已有录像时间」，创建后台任务。只读已归档 MP4，不临时补录。按片段显示处理进度、失败数、缺录像时段和命中；可刷新页面、选择旧任务并跳到对应录像秒数。

## 本地与 MinIO 切换
默认 `VOGLANDER_IMAGE_STORAGE_PROVIDER=LOCAL`，与原有图像功能共用 ImageStorageService 的本地 provider，持久化在 `app-data` 卷。切换到已有的 MinIO 实例，先建私有 bucket，使用只能操作该 bucket 的服务账号；这会切换整个站点的图像存储 provider：

```dotenv
VOGLANDER_IMAGE_STORAGE_PROVIDER=MINIO
VOGLANDER_IMAGE_STORAGE_MINIO_ENDPOINT=https://minio.example.internal:9000
VOGLANDER_IMAGE_STORAGE_MINIO_BUCKET=voglander
VOGLANDER_IMAGE_STORAGE_MINIO_ACCESSKEY=服务账号
VOGLANDER_IMAGE_STORAGE_MINIO_SECRETKEY=服务密钥
```

改配置后重启应用。切换只改变当前后端，不会自动搬运旧文件；如需保留旧证据，停用插件并迁移 `images/vision/` 的对象键，或切回原后端。MinIO API 需要访问目标 bucket、读取、列出、写入、删除对象和查询 bucket 区域的权限。默认不会自动建 bucket。

截图和视频只由经鉴权的控制台返回；工作端不公开监听，内部证据写入口要求回环地址及独立密钥。不要将 ZLM RTMP/RTSP、HTTP API 或工作端转发到公网。

## 归档和恢复
- FFmpeg 合成源推入 ZLM；插件后台持续接收 ZLM RTSP，保存完成的短 MP4。只有成功写入配置的存储后才入索引；搜索只读取已索引的文件。片段按录制节点的秒级时钟索引，播放器偏移以解码样本计（4 FPS）。同机位相邻命中合并，机位之间不合并。
- 元数据和任务保存在 `vision-data`；证据保留一小时，每 30 秒清理；单次离线窗口最长一小时，后台队列至多五任务。一处不足半秒的边界抖动不单列为录像缺口。索引尚未覆盖的部分显示为缺录像，不推断未出现。离线任务在服务重启时重新排队，在线抓拍中断则要求重试。
- 将 SQLite 卷和实际存储后端一起备份。单站点验收仅针对三路合成流，不是生产规模持续录像服务。

## 模型与自动验收
镜像构建内离线训练自定义 YOLO 头，不下载预训练权重。训练数据由仓库内脚本绘制。需要本机运行时，可查看 Dockerfile 的 Python CPU 依赖，执行 `python train.py` 与 `python -m unittest -v`。

前端安装锁文件依赖和支持 H.264 的 Chromium 后，在空的学习部署运行。管理员密码由 `VOG_ADMIN_PASSWORD` 环境变量传入：

```sh
VOG_TEST_STORAGE=LOCAL VOG_BASE_URL=http://127.0.0.1:8080 \
  node apps/web-antd/tests/synthetic-search-smoke.mjs
```

切换 MinIO 时使用空的独立部署并传 `VOG_TEST_STORAGE=MINIO`。截图保存在 `test-results/synthetic-search`。

本目录的独立分析服务与训练代码采用 AGPL-3.0，使用 [Ultralytics 8.3.200](https://github.com/ultralytics/ultralytics/tree/v8.3.200)。Voglander 主应用的授权不变。
