# CPU 人形／人脸类别检测候选与四路合成媒体验收

与总方案 [#147](https://github.com/lunasaw/voglander/pull/147) 配对。**通过的是固定公开模型在离线 Mac ARM64 CPU 夹具中的单帧及四路媒体推理和文件回看定位**。它不是模型准确率、真实人脸、身份识别、再识别、GPU、原生 Linux x86-64、HTTP Range／产品页面、任务执行或发布验收。

## 来源、摘要与再分发

| 用途 | 官方发布物（OpenCV Zoo commit `48b10fa505aeb51fbd127fc60a5c660040e823b7`） | SHA-256 |
| --- | --- | --- |
| 人形定位 | [MediaPipe Pose 检测阶段 ONNX FP32](https://github.com/opencv/opencv_zoo/tree/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/person_detection_mediapipe)，`person_detection_mediapipe_2023mar.onnx`，11,990,159 B；上游是 MediaPipe Pose，Zoo README 记录 TFLite→ONNX 转换链。这里只消费肩/髋位置，不将它宣称为跨镜全身追踪或外观 ReID。 | `47fd5599d6fa17608f03e0eb0ae230baa6e597d7e8a2c8199fe00abea55a701f` |
| 脸部区域检测 | [YuNet 固定输入 ONNX FP32](https://github.com/opencv/opencv_zoo/tree/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/face_detection_yunet)，`face_detection_yunet_2023mar.onnx`，232,589 B；不使用新版动态输入模型或任何特征模板，只输出虚构素材上的脸区域。 | `8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4` |

两个文件实际下载后匹配固定 Git LFS 声明的 SHA，不是 README 推断。人形目录明确 [Apache-2.0](https://github.com/opencv/opencv_zoo/blob/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/person_detection_mediapipe/LICENSE)；YuNet 目录明确 [MIT](https://github.com/opencv/opencv_zoo/blob/48b10fa505aeb51fbd127fc60a5c660040e823b7/models/face_detection_yunet/LICENSE)。再分发维持相应版权和许可；Apache-2.0 要保留适用通知、署名并记录修改。正式发布归档上游发布说明和 MediaPipe 转换链；OpenCV wheel 中也有自己的第三方许可清单，不能用模型许可证替代。不打包上游训练集、参考人像或示例录像。仓库中现有 [synthetic-vision](https://github.com/lunasaw/voglander/tree/a50455c554028875e070ad0c57ce5dd03544e2ee/plugins/synthetic-vision) 为独立 AGPL-3.0 CPU sidecar、在镜像中用合成素材自训练，不下载预训练权重；现有 ONVIF 人形可接配置权重，不能据此称某个可分发的外部权重已批准。

Runtime：Python 3.12.11；[opencv-python-headless 4.12.0.88](https://pypi.org/project/opencv-python-headless/4.12.0.88/) + [NumPy 2.2.6](https://pypi.org/project/numpy/2.2.6/) 固定 wheels。两套官方 glibc 2.17+ Linux ARM64 / x86-64 哈希见 [独立夹具](../../../plugins/vision-runtime/runner/acceptance/cpu-models/)；ARM64 下载并逐个对照 PyPI digest，x86-64 只核对可用 ABI/摘要，没有执行。OpenCV 指定 `DNN_BACKEND_OPENCV` 与 `DNN_TARGET_CPU`，无模型下载 fallback、GPU 路径、相机地址或真实素材。保留 wheels 内 OpenCV 与 NumPy 的 LICENSE 和第三方 notices。

## 实测结果

1. 单帧：完全自行程序绘制 480×480 虚构身体及 320×320 虚构头像，模型分别命中 1 次（0.854565 / 0.906346），同构空场景均 0 次。几何只用于生成输入，事件来自固定 ONNX 的实际神经网络推理。
2. 媒体：44 帧／10 fps。预设正例帧 6–16、25–36，余下 21 帧负例；正例横向移动、17–24 帧有间断。人形阈值 0.50、人脸阈值 0.60。FFmpeg 8.1 先把生成帧编码成 H.264 MP4，再无重编码封装 MPEG-TS；在线通过限速、188 字节对齐的本地 FIFO 喂送，不是从已写完的文件一次性解码。每种模型的 online/offline 解码 BGR SHA逐帧一致。

| 模型和路径 | 帧数 | 阳性／阴性 | 首命中 | 断后首命中 | 在线首检测早于生产者发完 | 独立 MP4 回看匹配 |
| --- | ---: | ---: | --- | --- | --- | --- |
| 人形 / 在线 MPEG-TS | 44 | 23／21 | 0.6s | 2.5s | 是 | 3/3 |
| 人形 / 离线 MP4 | 44 | 23／21 | 0.6s | 2.5s | 不适用 | 3/3 |
| 人脸 / 在线 MPEG-TS | 44 | 23／21 | 0.6s | 2.5s | 是 | 3/3 |
| 人脸 / 离线 MP4 | 44 | 23／21 | 0.6s | 2.5s | 不适用 | 3/3 |

跟踪 ID 只是同一路、短片位置关联中的“1”与“2”，间断后重置，不可跨路径关联。每路均在新的 MP4 解码器中按时间锚 0.6/1.9/2.5 秒跳转，匹配原观察时的解码 BGR SHA；1.9 秒重跑对应模型仍为负例。每组原始寻址 digest：
- 人形：`596dcb57f801c56070c765d25e03ca37514b550745c968f29d518723f9e5cbed` / `ba323e5a93289ef479bdda1585823017d46099a7287f31477271029d9a097bf1` / `e202c8e5524b54f4076ce344fb3e59336497566c98d447b0972380d3b8e9b517`。
- 人脸：`5f6ee1ca9f6c2d81be100b3d0b11ce16d161f4f0a9e0e27cd51d60d503773911` / `3061895741a19ac1197ab66655e664331303b3ed397076c1b21c6f731cbe3029` / `b7b45d0b19dedb7e8938903272b5e46473494efae9f6482e629bc1bff8a3e7e7`。

原记录 SHA256：单帧证据 `60c2f676184622c209eacec776bc7b62cae5bcd207d4bae533a0e1ae737f2014`，四路事件及 seek 证据 `ca08db26290c399dd1d378a27f1f3cb2a15908e31c478ef3720bf9e69ac5515f`。未复用 [#160](https://github.com/lunasaw/voglander/pull/160) 的几何检测器，只有同类的媒体时钟/回看证据方法。

## 复跑隔离门槛

从 [#162](https://github.com/lunasaw/voglander/pull/162) 准备可核 Conda 启动器和 24 个离线归档，指定 `CONDA_FIXTURE_DIR`；不是复用其 prefix 或 cache。把[独立夹具目录](../../../plugins/vision-runtime/runner/acceptance/cpu-models/)中的脚本与 requirements.lock 复制到新的 `MODEL_FIXTURE_DIR`，先运行 `python3 fetch_public.py "$MODEL_FIXTURE_DIR"` 下载公开钉死输入，后运行 `bash run-video.sh`。需已经加载测试的 ARM64 镜像（与 #162 相同）及本机 FFmpeg。采集/推理容器无网、非root、只读根，推理前测得目标 prefix 不存在、包缓存空，pip hash 安装及检查成功，推理容器仅挂只读新 prefix；FFmpeg 在 Docker 外只读写该夹具生成的本地文件，以协议白名单禁止外部输入。运行后自有容器/卷为 0。只提交复跑源与校验值，不提交模型二进制、训练图片、素材视频或 wheel。正式 Linux x86-64 rootless runner 与产品浏览器证据仍需单独验收。
