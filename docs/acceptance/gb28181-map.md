# 设备地图与识别事件

## 部署
从之前的合成检索版本升级前后端，附加 `compose.map.yml`。独立部署设备地图不要求安装视觉插件。要看合成识别事件，额外附加上一版的 `compose.vision.yml`。

- `VOG_AMAP_JS_KEY`：本域名下已授权的高德 Web JSAPI 2.0 Key。安全密钥不写入前端，用 HTTPS 反向代理里的私有配置注入；参考 `deploy/single-site/amap-nginx.example.conf` 和[官方安全代理说明](https://lbs.amap.com/api/javascript-api-v2/guide/abc/jscode)。该示例应放在站点已有的认证／入口限流后面，并在高德平台做域名与调用限制。
- `VOG_DEVICE_MAP_DATUM`：部署内位置源已确认统一时填 `WGS84` 或 `GCJ02`。未知时默认 `UNKNOWN` 不绘点，仍显示原始设备上报。WGS84 通过高德 `convertFrom` 转一次；GCJ-02 直接使用。混用厂商坐标系的站点不能假设统一基准。
- `VOG_DEVICE_MAP_BINDINGS`：识别来源与国标设备 ID 的明确对应，格式 `north=34020000001320000081,studio=34020000001320000082`。无绑定时事件显示未定位，不用默认地标。点击历史事件查询该时刻以前最近收到的位置，不拿现在的点替历史位置。
- 每条在线机位判定、离线片段未命中／失败、离线命中区间记录到独立的 `recognition_event` 表；包含任务、来源、时间、结果、模型版本、媒体及偏移。保留期沿用合成证据的一小时策略，不回填旧任务。

## 电影参考与验收边界
[Cantina Creative](https://www.cantinacreative.com/film/furious-7) 的《速度与激情 7》画面同时用到了 **卫星地图与红色已知路线**、**多路真实画面与候选队列**、**能切回原始视频的锁定框**。借这些叙事线索，不复刻电影的无所不知能力。落到本项目：
- 摄像机红点是当时的位置报告；不等于行人 GPS。地图缩放、定位、标记都用同一转换后的经纬度。卫星、矢量底图切换不重置视角。
- 独立用已授权同一演员的两台机位原片做后续验收。用正常 YOLO 的 `person` 类模型做检测；跨机位匹配按本次会话中的授权目标进行，不搜索姓名或公共人脸库。
- 五秒是观察周期，不是对人在盲区的插值。设计验收帧：A 看到目标 → 盲区 → B 看到同一目标；加一名相似穿着干扰者、一次遮挡和一次断流，分别记录未命中、不确定、失败和重获。两机位时间与原片可核对，不能凭生成的轨迹宣称通过。
- `map-position-e2e.py` 用两路独立模拟国标设备发实际 SIP 登记与移动位置上报，核对原始经纬度和历史事件绑定。真实高德瓦片与所有真实设备的直播、录像回放、位置与事件联动，仍需使用对应密钥、授权网段和设备清单验收。

## 可复现的独立行人检测
在本地下载可信的官方 YOLO11n 权重，以及获授权的本地图片。安装此插件 Dockerfile 里的 CPU 依赖后可独立运行：
```sh
python plugins/synthetic-vision/person_model_probe.py --weights /path/to/yolo11n.pt \
  --image /path/to/authorized.jpg --output /path/to/prediction.png
```
实测 Ultralytics 官方公开测试街景 `bus.jpg`，检测出 4 名行人。此脚本不接入生产流，也不测试两个人是否同一身份。

浏览器契约测试 `apps/web-antd/tests/device-map-contract.mjs` 使用真实后端的两台模拟设备输入，但替换地图 SDK 来断言 pin / center 交互。不要把它当成高德图层验收。跑实图时还需用同一个授权 Key 和部署域名测试缩放、居中、卫星图层及证据历史点。

选用 [EPFL WILDTRACK](https://www.epfl.ch/labs/cvlab/data/data-wildtrack/) 可补充同步多视角的离线基线，但它不能代替测试场地上同一演员从 A 走到 B 的顺序验收。
