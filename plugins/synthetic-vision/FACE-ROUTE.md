# 天眼演练：合成五机位人脸检索
这是隔离演练，不是任意真人搜脸。页面只能按代号或样本卡选择根目录中两位虚构角色，无照片上传、无任意 RTSP 地址、无全网接入。图像是为演练生成的虚构角色画面；五路 FFmpeg 用相同虚构人物的不同光照、角度和场景合成运动。不要将验收结果外推到独立实拍或真实身份。

## 部署
前后端切到 `feat/synthetic-face-five`。按单站点说明配置随机秘密和本地 / MinIO 存储。配置高德 Web JSAPI Key、授权域名和私有安全代理（见 [设备地图](../../docs/acceptance/gb28181-map.md)）。然后从 `deploy/single-site` 启动：

```sh
docker compose -f compose.yml -f compose.vision.yml -f compose.map.yml -f compose.face.yml \
  up --build -d --wait
```

`compose.face.yml` 使镜像下载 OpenCV Zoo 的两个固定 ONNX 权重并验证 SHA-256，不带入用户素材。保留对 YOLO 演练的兼容，但新页面不使用 YOLO 行人结果来猜身份。许可证随模型下载；使用前检查 [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) 和 [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) 的授权。

五处演练区域依次为 A 北门、B 实验室、C 西廊、D 广场、E 东门，来源分别为 `north`、`studio`、`west`、`plaza`、`east`。运行 [模拟五台国标设备](../../deploy/single-site/tests/map-position-e2e.py)（独立回环站点、启用测试 SIP 密码、先导出管理员口令和 `VOG_TEST_SIP_PASSWORD`，向脚本传 `--five`）触发真实的位置上报。区域的边界是演练显示框，不是实际摄像机覆盖多边形。坐标基准要与设备一致。没有历史坐标即保留画面但不在地图伪造点位。

模拟器编号与部署绑定对应：

```dotenv
VOG_DEVICE_MAP_BINDINGS=north=34020000001320000081,studio=34020000001320000082,west=34020000001320000083,plaza=34020000001320000084,east=34020000001320000085
```

## 操作和持久化
1. 站点主管理员打开左侧「天眼演练」，点击「登记合成样本」，选中有参考人脸的角色后开始搜索。
2. FFmpeg 播放五路不同背景的模拟视频至 ZLM；平台常规每台机位每 5 秒调用 ZLM `getSnap`，命中机位加密至每秒。YuNet 找到人脸及关键点，SFace 对齐后做短向量比对；另一位内置角色是负例。可确认的相似度是模型分数，不是“身份正确的概率”。
3. 流程约 93 秒。地图的红色编号是已确认命中的先后顺序；点位旁的方向箭头指下一已知点，不能当作实际和实时的移动路径。盲区不画连线、也不推算位置。两轮有效抓拍都没找到已锁定目标时进入「丢失」。抓拍失败单独记录，不假装看过该机位。B 拍到符合门槛的脸后写「重新命中」。地图只标事件发生时的历史摄像头位置，不画盲区，也不把摄像头坐标当成行人 GPS。
4. 点击时间线里的 A/B 命中或地图标记，看当轮截图和匹配框；「打开原始截图」显示原始 JPEG，而不是生成一张新的参考图。

`face-route.sqlite` 中：`face_subject` 保存固定合成角色花名、参考图存储键、模型版本和样本向量；`face_run` 保存任务，`face_run_clock` 保存推流时钟起点；`face_event` 完整记录各轮到期机位的判定、关键状态、时间、分数、检测框和证据键；`face_recording` 保存五路对应的 MP4 存储键，`face_proof` 跟踪证据清理。样本向量不会由 API 返回。任务和演练证据约一小时清理，固定合成样本保留在管理员专有的学习环境。切换证据后端不会自动迁移已有证据；初始化新站点时使用新的数据卷。鉴权沿用 Voglander 站点主管理员。

## 端到端验收
先运行位置模拟与高德真图部署，然后在前端仓库执行：

```sh
VOG_BASE_URL=http://localhost:8080 VOG_EXPECT_MAP=1 node apps/web-antd/tests/face-live-smoke.mjs
```

提供 `VOG_ADMIN_PASSWORD`，可选 `CHROMIUM_EXECUTABLE`。验证浏览器、真实高德瓦片、SIP 设备位置、真实 FFmpeg/ZLM 抓拍、模型比对、数据库持久化和证据鉴权。测试截图按步骤剪成 PR 的 GIF，不用手画效果图。实体摄像头兼容性与真人跨镜头准确率不在本演练的验收范围。

### 机位直播与事件回放

- 常规每台机位 5 秒采样；一次确认命中后仅锁定机位以每秒一次为目标，其他机位目标仍为 5 秒。抓拍和推理耗时会影响实际返回间隔。锁定机位连续两次有效无命中恢复常规，媒体故障不等同于人离开视野。
- 事件卡的固定截图与下方 WebRTC 直播独立。WHEP 只允许管理员访问本次演练已经实际命中过且仍运行的五路内置 FFmpeg 流，不接受外部流地址。RTC 网络端口沿用单站点设备点播设置。
- 五路合成片源以 MP4 保存到同一证据存储，事件时间轴回放从该机位事件前约 4 秒开始，约后 6 秒暂停，碰到片头、片尾则截到有效范围。该时间是相对于 FFmpeg 推流起点的近似位置，不保证帧级同步。没有命中的丢失节点不展示视频。证据和事件沿用演练有效期（约 1 小时），以前未归档的演练不补生成录像。
- 这是在线演练功能，不是后台常驻任务，也不按日期扫描历史录像。
