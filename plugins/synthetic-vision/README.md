# 合成视频分析插件
仅用于学习和回放验收。数据是程序绘制的三种机器人角色。YOLO 检测框和类别来自自训练模型；类别 ID 用于检索，不生成或匹配人脸向量，不识别真人。点位是内置场景的区域，不是实时位置。

## 部署和操作
先按 [单站点部署](../../deploy/single-site/README.md) 初始化 .env，前后端用同一 feature 分支。仅在独立学习环境启用，不建议和现场设备共用站点。
```sh
cd deploy/single-site
docker compose -f compose.yml -f compose.vision.yml up --build -d --wait
```
登录初始站点管理员，在「合成视频检索」打开插件开关，选择北门、实验室或南厅，点击「开始分析」。任务完成后，输入角色名或点击角色快捷选项。北门生成阿特拉斯和诺瓦，实验室生成猎户和阿特拉斯，南厅生成诺瓦和猎户。第一次只跑北门时，检索猎户应为空。点击命中记录可跳到该录像的首个稳定检测偏移。

## 数据流与边界
FFmpeg 推送程序生成的 H.264 → ZLM → 插件通过 RTSP 拉流录 MP4 → CPU YOLO 按每秒四帧离线推理 → SQLite 索引摄像点位与视频偏移 → Voglander 按角色查询和鉴权回放。每次只跑一个约 10 秒的合成场景。最近 30 次任务和录好的 MP4 保存在独立的 vision-data 卷；重启中断的任务标为失败。停止容器后备份整个卷；移除该部署覆写不删除已有卷。

插件随部署注册，不接受模型上传、任意流 URL、真实摄像头，也不支持在线安装第三方插件。工作端只监听回环；默认部署不挂载此端点。控制台和录像均要求站点主管理员的 Bearer token。禁止将 RTMP/RTSP 或工作端转发至公网。

## 重建权重
在此目录，使用 Python 3.12、FFmpeg 和 CPU 依赖：
```sh
python -m venv .venv
. .venv/bin/activate
pip install --extra-index-url https://download.pytorch.org/whl/cpu \
  torch==2.6.0+cpu torchvision==0.21.0+cpu ultralytics==8.3.200
python train.py
python -m unittest -v
```
镜像构建时从源码训练并写入权重，仓库不分发预训练文件。训练只使用本目录生成的合成图，不下载数据或预训练权重。保存前用独立的场景种子检查两个角色同时出现及空画面的结果。模型仅适用于这三个合成类别。若在已有部署替换权重，先重建插件镜像。

## 浏览器验收
在前端仓库安装锁文件依赖及 Chromium 后，使用空的学习实例运行：
```sh
pnpm exec playwright install chromium
VOG_BASE_URL=http://127.0.0.1:8080 node apps/web-antd/tests/synthetic-vision-smoke.mjs
```
管理员密码通过 VOG_ADMIN_PASSWORD 环境变量传入。测试覆盖匿名拦截、正式菜单、启用、北门 RTSP 拉流、猎户无结果、阿特拉斯点位和录像帧像素。截图在 test-results/synthetic-vision。

本目录的独立分析服务、训练脚本与权重采用 AGPL-3.0；该分析服务使用 [Ultralytics 8.3.200](https://github.com/ultralytics/ultralytics/tree/v8.3.200)。Voglander 主应用的授权不变。
