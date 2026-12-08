# Voglander：启动与图像采集候选验收记录

结论：**本轮已测用例通过，整体尚未签字，不合并。** 真实高德驾驶、步行路线在这套候选上的完整链路未验。未发布包、未部署生产，未修改 Mac 现用实例。

## 验收对象

| 组成 | 验收提交 |
| --- | --- |
| 图像采集后端 [#142](https://github.com/lunasaw/voglander/pull/142) | `bbd6615d2d3558f676e398702f25836fa29efbaf` |
| 生产启动后端 [#143](https://github.com/lunasaw/voglander/pull/143)，基于启动修复 [#141](https://github.com/lunasaw/voglander/pull/141) | `f65e93f2f7baa5a8c0460758ce0595667808de54` |
| 图像采集前端 [#47](https://github.com/lunasaw/voglander-vben-frontend/pull/47) | `cdf31e61915fc085e5c6c8fd650c3bf792393d2b` |
| 生产启动前端 [#46](https://github.com/lunasaw/voglander-vben-frontend/pull/46) | `f69c1ae460310c612a3c9ed2f42b76cfd71e45e1` |

这些提交在临时 CI 工作树组装，不代表在 GitHub 上合并了 PR。以下各 job 共用此候选的对应代码，但使用独立数据库、卷和测试数据。

## 已通过

| 范围 | 实测 | 证据 |
| --- | --- | --- |
| 标准生产 Compose，空卷启动 | 仅用生产 Compose，不加覆盖，不手灌数据。首次启动显示 8 条隔离样例；默认协议台可完成真实隔离 SIP 注册，关闭后接口被拦截；ZLM 收到两次真实心跳后上线。 | [冷启动 job](https://github.com/lunasaw/voglander/actions/runs/47962937546/job/147129687213) |
| 同卷整套重启 | 8 条样例不增不丢；协议台关闭设置保留且可重新开启；重新收到两次真实 ZLM 心跳。 | [同卷重启日志](https://github.com/lunasaw/voglander/actions/runs/47962937546/job/147129687213) |
| 天眼到图像采集 | 浏览器仅传行政编码和目录版本，可选区内通道、排除区外通道。创建采集任务后硬刷新仍有历史；由该任务实际产出图片，认证下载后用 FFmpeg 解码一帧。真实模拟设备源，不是假图片。24 次连续数据库健康检查均有响应。 | [配对浏览器 job](https://github.com/lunasaw/voglander/actions/runs/47962937546/job/147129686891) |
| GB28181 直播及设备录像 | 浏览器 WebRTC 解码 640×360；查询并播放设备侧归档，拖动后按新时间窗开新会话并出画，停止释放，空时间段返回空。 | [直播与设备录像日志](https://github.com/lunasaw/voglander/actions/runs/47962937546/job/147129686891) |
| GB28181 云录像 | 同候选另起空卷模拟实例，实时点播、自动写盘、查询及浏览器实际回放；授权 Range 返回 HTTP 206 MP4，匿名和无效票据被拒。 | [云录像日志](https://github.com/lunasaw/voglander/actions/runs/47962937546/job/147129686891) |
| ONVIF 浏览器实际媒体 | 主码流 FLV/WebRTC、子码流 WebRTC；设备新录 MP4、时段查询及 FLV 解码；产品云录像启动、停止、查询时间轴、640×360 解码；模拟画面人物形状检测有目标命中，空场景零命中。 | [ONVIF 完整工作流](https://github.com/lunasaw/voglander/actions/runs/47962937550/job/147129655402) |
| 图像区划数据库 | SQLite 随默认 Compose 实测；另用原生 MySQL 8.4、PostgreSQL 17.11，各验证新库初始化、重复应用区划设置迁移、显式绑定、区域过滤、建单与不可变历史、旧版本写入拒绝和所有权隔离。校验实际 JDBC 引擎，不会退回 SQLite 假通过。 | [双数据库专项](https://github.com/lunasaw/voglander/actions/runs/47962937589/job/147129655465) |

## 未通过与未验证

- **未通过：** 上表所列最新运行未见失败；较早的云录像超时、旧版 ONVIF 测试等待过时接口、数据库验证凭日志猜引擎，均不作为通过证据。
- **未验证：** 当前候选未用真实高德 Web 服务 Key 验证驾车与步行几何在产品地图上的完整链路。以前的真底图与独立路线验证不替代本轮结果。隔离环境需以文件挂载合法的路线 Key，然后运行 `TY_REQUIRE_ACTUAL_AMAP_ROUTES=1` 的 [正式验收脚本](../../scripts/tianyan/README.md)，复查往返驾车和步行、参考线显示及无凭据降级；不把 Key 放进日志、提交或前端。
- **范围说明：** 模拟设备按真实协议供流，不等价于物理设备兼容认证、生产规模压测或跨站运行。双数据库专项不代表用 MySQL／PostgreSQL 各自跑过完整媒体栈。当前区域筛选是设备候选和任务历史，不等于独立图片资产库按区筛选。

## 复跑入口

- [生产启动与组合浏览器工作流](../../.github/workflows/image-collection-region-e2e.yml)
- [ONVIF 浏览器工作流](../../.github/workflows/onvif-release-e2e.yml)
- [图像双数据库工作流](../../.github/workflows/image-collection-db-e2e.yml)
- [生产启动验收门槛](https://github.com/lunasaw/voglander/blob/f65e93f2f7baa5a8c0460758ce0595667808de54/deploy/single-site/STARTUP-ACCEPTANCE.md)
