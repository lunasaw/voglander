# Voglander Architecture Diagram Redesign Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将现有 Voglander 架构 PNG 忠实重绘为专业蓝绿扁平风、完全可编辑且经过视觉验证的 Draw.io 架构图。

**Architecture:** 使用手写 Draw.io XML 精确控制纵向分区、嵌套容器、独立节点和正交连线，以原图为语义基线逐区重建。通过 draw.io 桌面 CLI 导出预览和内嵌源数据的 PNG，并使用结构校验与逐区视觉对照验证完整性。

**Tech Stack:** Draw.io XML、draw.io Desktop CLI、drawio-skill `validate.py` 与 `repair_png.py`、Codex 图像视觉检查。

## Global Constraints

- 原始 `doc/1.0.7/ARCHITECTURE.png` 必须保持不变。
- 不重新设计 Voglander 软件架构，不新增原图未表达的模块、协议、数据库或调用关系。
- 保留顶部前端、中央七层、左侧入站链路、右侧媒体闭环、底部多节点流程、基础设施和图例的整体顺序。
- 节点、文字和连线必须是原生可编辑 Draw.io 元素，不能将原 PNG 作为背景或把分区栅格化。
- GB28181 入站链路使用蓝色，出站命令链路使用橙色，媒体流与 Hook 闭环使用绿色。
- 输出文件固定保存到 `doc/1.0.7/`。

---

## File Map

- Create: `doc/1.0.7/ARCHITECTURE.drawio` — 完整可编辑架构图源文件。
- Create: `doc/1.0.7/ARCHITECTURE-preview.png` — 无内嵌 XML、用于视觉审阅的预览图。
- Create: `doc/1.0.7/ARCHITECTURE.drawio.png` — 内嵌 Draw.io XML 的可编辑 PNG。
- Preserve: `doc/1.0.7/ARCHITECTURE.png` — 原图基准，不修改。

### Task 1: 建立画布、分区与视觉系统

**Files:**
- Create: `doc/1.0.7/ARCHITECTURE.drawio`
- Reference: `doc/1.0.7/ARCHITECTURE.png`

**Interfaces:**
- Consumes: 已批准的设计说明和原图视觉信息。
- Produces: 带稳定 ID 的画布骨架，供后续任务添加节点与绑定连线。

- [ ] **Step 1: 确认 draw.io CLI 与默认样式状态**

依次检查 `drawio --version`、`draw.io --version` 和 `/Applications/draw.io.app/Contents/MacOS/draw.io --version`，记录第一个可用的命令及主版本。检查 `~/.drawio-skill/styles/` 是否存在 `"default": true` 的用户预设；无预设时使用设计说明中的蓝绿扁平风。

- [ ] **Step 2: 创建纵向画布与顶级区域**

在 `ARCHITECTURE.drawio` 中创建标题、前端、左侧 GB28181、中央后端、右侧媒体闭环、底部多节点能力、基础设施和图例容器。所有坐标和尺寸对齐 10px 网格，容器使用浅色标题带、1.5px 边框和统一圆角。

- [ ] **Step 3: 建立中央七层容器**

在中央后端容器内按顺序创建 `voglander-web`、`voglander-service`、`voglander-integration`、`voglander-manager`、`voglander-repository`、`voglander-client`、`voglander-common`，使用稳定 ID `layer-web` 至 `layer-common`，并保证子节点坐标相对父容器。

- [ ] **Step 4: 运行首次 XML 结构检查**

Run:

```bash
python3 /Users/weidian/.codex/skills/drawio-skill/scripts/validate.py doc/1.0.7/ARCHITECTURE.drawio --score
```

Expected: XML 可解析，无重复 ID、保留 ID 误用或非法父子关系。

### Task 2: 重绘中央 Voglander 七层模块

**Files:**
- Modify: `doc/1.0.7/ARCHITECTURE.drawio`
- Reference: `doc/1.0.7/ARCHITECTURE.png`

**Interfaces:**
- Consumes: Task 1 的 `layer-*` 容器 ID。
- Produces: 每个模块的稳定节点 ID，供左右链路和层间关系连接。

- [ ] **Step 1: 添加 Web 与 Service 节点**

按原图加入 Controller、过滤器、InternalAuthFilter、内部命令接口、FastJSON2 转换带、DeviceAgreementService、MediaPlayServiceImpl 和 MediaProtocolRouter；保留技术说明和换行层级。

- [ ] **Step 2: 添加 Integration 节点**

按原图的三个子分区加入 GB28181 集成、出站命令通道和其他集成节点，包括 VoglanderBusinessNotifier、Gb28181ProtocolHandler、Gb28181MediaProtocolHandler、VoglanderServerCommand、CommandHandlerRegistry、StreamProxyZlmWrapperService、SipMessageTracerService、EasyExcelService/IPService。

- [ ] **Step 3: 添加 Manager 节点与会话状态机**

加入 ShardDispatcher、EventShard、InboundEventDispatcher、MediaSessionManager、DeviceNodeRouteService、NodeAliveService、InternalCommandForwardService、DelayedCacheEviction，以及 `INIT → ESTABLISHED → PLAYING → TEARDOWN → CLOSED` 状态机。

- [ ] **Step 4: 添加 Repository、Client 与 Common 节点**

保留原图中的 DO/Entity、Mapper/XML、RedisCache、RedisLockUtil、Repository Service、DTO/VO/QO、Service Interface、Feign/Remote API、Constants/Enum、ResultDTO、Utils、Annotations。

- [ ] **Step 5: 添加中央层间双向关系**

使用中性灰蓝正交箭头表达原图相邻层之间的上下关系；分散连接点，避免箭头堆叠和文字遮挡。

### Task 3: 重绘左右核心链路

**Files:**
- Modify: `doc/1.0.7/ARCHITECTURE.drawio`
- Reference: `doc/1.0.7/ARCHITECTURE.png`

**Interfaces:**
- Consumes: Task 2 的业务、协议、路由和媒体节点 ID。
- Produces: 三种语义颜色明确、方向与原图一致的核心链路。

- [ ] **Step 1: 添加前端及 HTTP/REST 连接**

创建 `前端（vue-vben-admin）` 节点及 `管理后台 / 监控大屏 / AjaxResult` 说明，与中央 Web 层用双向 HTTP/REST（JSON）连接。

- [ ] **Step 2: 添加左侧设备与 SIP 入站链路**

创建 IPC、NVR、下级平台、SIP 报文交互说明、sip-gateway、VoglanderBusinessNotifier、ShardDispatcher、EventShard、InboundEventDispatcher、Gb28181ProtocolHandler 和三类状态更新；按原图方向使用蓝色正交箭头。

- [ ] **Step 3: 添加右侧媒体流与 Hook 闭环**

创建前端点播/回放请求、MediaPlayServiceImpl、选择媒体节点、Gb28181MediaProtocolHandler、IPC/NVR、ZLMediaKit、HTTP Hook 回调和 StreamProxyZlmWrapperService；按原图方向使用绿色正交箭头，并将回流连接到中央对应节点。

- [ ] **Step 4: 检查跨栏连接路径**

逐条确认跨栏连线只经过预留走廊，不穿过无关卡片；多条边连接同一节点时使用不同 `exitX`、`entryX` 或显式路径点。

### Task 4: 重绘底部能力、基础设施与图例

**Files:**
- Modify: `doc/1.0.7/ARCHITECTURE.drawio`
- Reference: `doc/1.0.7/ARCHITECTURE.png`

**Interfaces:**
- Consumes: Task 2 的 DeviceAgreementService、VoglanderServerCommand、CommandHandlerRegistry、DeviceNodeRouteService 和 InternalCommandForwardService 语义。
- Produces: 完整底部区域与全图图例。

- [ ] **Step 1: 添加多节点命令发布与路由流程**

按原图顺序创建业务发起出站命令、DeviceAgreementService、VoglanderServerCommand、CommandHandlerRegistry、设备执行、DeviceNodeRouteService、Redis 映射、目标设备是否在本节点判断、InternalCommandForwardService 和目标节点；主流程使用橙色正交箭头，映射/远程辅助路径使用橙色虚线。

- [ ] **Step 2: 添加基础设施组件**

保留 MySQL 8.2.0、SQLite、Redis 7+、ZLMediaKit 和 SkyWalking 9.1.0，以及用途/环境说明。数据库使用可编辑圆柱体，其他组件使用统一图标化卡片或原生形状。

- [ ] **Step 3: 添加图例**

创建 GB28181 入站事件链路、GB28181 出站命令链路、媒体流代理与 Hook 闭环三种线色图例，以及 SPI、事件分片串行、状态机、Wrapper、FastJSON2 五种设计特性标签。

- [ ] **Step 4: 运行完整结构校验**

Run:

```bash
python3 /Users/weidian/.codex/skills/drawio-skill/scripts/validate.py doc/1.0.7/ARCHITECTURE.drawio --score
```

Expected: 无悬空边、重复 ID、非法父子关系；没有严重节点重叠。

### Task 5: 导出、视觉对照与最终交付

**Files:**
- Create: `doc/1.0.7/ARCHITECTURE-preview.png`
- Create: `doc/1.0.7/ARCHITECTURE.drawio.png`
- Verify: `doc/1.0.7/ARCHITECTURE.drawio`

**Interfaces:**
- Consumes: Task 4 完整且结构校验通过的 Draw.io XML。
- Produces: 普通预览 PNG 和内嵌可编辑源数据的交付 PNG。

- [ ] **Step 1: 导出无内嵌 XML 的预览 PNG**

Run，使用 Task 1 识别出的实际 CLI 替换 `<DRAWIO>`：

```bash
<DRAWIO> -x -f png --width 2000 -b 20 -o doc/1.0.7/ARCHITECTURE-preview.png doc/1.0.7/ARCHITECTURE.drawio
```

Expected: 生成宽度不超过 2000px 的完整纵向预览。

- [ ] **Step 2: 与原图逐区视觉对照**

依次核对标题与前端、左栏、中央七层、右栏、底部路由、基础设施和图例。检查遗漏节点、错误文字、错误箭头方向、裁切、重叠、越界和穿越无关节点的连线；最多进行两轮定点 XML 修正和重新导出。

- [ ] **Step 3: 导出内嵌源数据的最终 PNG**

Run:

```bash
<DRAWIO> -x -f png -e -s 2 -b 20 -o doc/1.0.7/ARCHITECTURE.drawio.png doc/1.0.7/ARCHITECTURE.drawio
python3 /Users/weidian/.codex/skills/drawio-skill/scripts/repair_png.py doc/1.0.7/ARCHITECTURE.drawio.png
```

Expected: PNG 可由严格解码器读取，并可在 Draw.io 中恢复完整 XML。

- [ ] **Step 4: 执行最终验证**

Run:

```bash
python3 /Users/weidian/.codex/skills/drawio-skill/scripts/validate.py doc/1.0.7/ARCHITECTURE.drawio --score
file doc/1.0.7/ARCHITECTURE-preview.png doc/1.0.7/ARCHITECTURE.drawio.png
git diff --check
git status --short
```

Expected: 结构检查通过；两个 PNG 均识别为有效 PNG；无空白错误；变更范围只包含本计划的交付文件和计划文档。

- [ ] **Step 5: 提交交付文件**

```bash
git add doc/1.0.7/ARCHITECTURE.drawio doc/1.0.7/ARCHITECTURE-preview.png doc/1.0.7/ARCHITECTURE.drawio.png docs/superpowers/plans/2026-08-12-architecture-diagram-redesign.md
git commit -m "docs(architecture): add editable system diagram"
```
