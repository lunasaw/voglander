# ONVIF Events V1 · B1 客户端原生契约

2026-12-26。提供方 Onvif-Proxy，消费方 Voglander 正式系统订阅 B2。
基线 `325f599e257ff9a187464d2297ccbacfe4ad9446`，本地候选
`io.github.lunasaw:onvif-client:0.1.5-event-v1-SNAPSHOT`（同版本父 POM）。
仅为 SDK 级约定。输入是合成 SOAP 1.2 文档，可在本目录执行
`shasum -a 256 -c SHA256SUMS`。不连接设备，无需凭据。

## 调用、限时和释放

客户端使用 Event 服务端点 `https://camera.invalid/events` 获取属性并创建订阅。
后续请求使用该次成功响应的 `SubscriptionReference/wsa:Address`。
沿用同主机、禁止 HTTPS 降级、禁止地址带用户信息或片段、禁止重定向的校验。
带 ReferenceParameters 的端点仍不支持。认证选项与旧版相同。
样例省略可选安全头。WS-Addressing 采用 `http://www.w3.org/2005/08/addressing`，
To 等于本次目标，Action 同 SOAP Content-Type 的 action。

| 顺序 | 原生请求与响应 | 动作后缀及独立可见结果 |
|---|---|---|
| 1 | properties-request.xml → properties.xml | EventPortType/GetEventPropertiesRequest，核对实际 TopicSet 与每段绑定。只读，无订阅 |
| 2 | subscribe-request.xml → subscribe.xml | EventPortType/CreatePullPointSubscriptionRequest，取得专属地址和服务器期限 |
| 3 | pull-request.xml → pull.xml 或 pull-boundaries.xml | PullPointSubscription/PullMessagesRequest，按通知顺序读取，不重复提交请求 |
| 4 | pull-request.xml → pull-empty.xml | 正常空拉取，不推定掉线或状态变化 |
| 5 | sync-request.xml → sync.xml | PullPointSubscription/SetSynchronizationPointRequest，后续 Initialized 属于同步 |
| 6 | renew-request.xml → renew.xml | SubscriptionManager/RenewRequest，返回同地址和新期限 |
| 7 | unsubscribe-request.xml → unsubscribe.xml | SubscriptionManager/UnsubscribeRequest，退订后计数归零，再拉取或再退订均应失败 |
| 异常 | fault.xml | SOAP Fault 不得当作空批。异常不回显原文，失败后由持有者释放仍存活的订阅 |

前五种 Event 操作 Action 前缀为 `http://www.onvif.org/ver10/events/wsdl/`，
Renew/Unsubscribe 的前缀为 `http://docs.oasis-open.org/wsn/bw-2/`。
XML 体分别用 `http://www.onvif.org/ver10/events/wsdl` 和
`http://docs.oasis-open.org/wsn/b-2`。时间均为设备原文，订阅及续订有效时长 (0,3600s]，
Pull 等待 (0,20s]，MessageLimit 1–100。OnvifClient 传输超时 (0,30s]，
默认 4s，示例推荐 8s 配合 3s 拉取等待。显式 Digest 模式仅接受一次挑战重试。
设备 CurrentTime 和 TerminationTime 缺失时返回空文本，不用本地时间补造。
平台应校验先后、时差和期限，并按余量续订。超时或中断取消在途请求并分别抛
`HttpTimeoutException` 或 `InterruptedException`，SOAP/拒绝可读
`OnvifClient.OnvifException.status()`，404 可能表示已过期。
SDK 不自动续订、重建或退订。持有者取消本代任务后执行退订，释放失败要记录脱敏诊断。
创建失败且未取得安全地址时不猜测回收端点。

## 公开约定

所有新类型均为 `io.github.lunasaw.onvif.client.EventClient` 的嵌套公开类型。
调用者继续使用原构造器、Credentials、Subscription 以及生命周期方法。
原 pull、pullDetailed、decodePullMessages 和返回模型保持不变。

- `getEventProperties(Credentials)` 返回 `EventProperties`。
  `topics()` 为不可变 `List<Topic>`。静态入口 `decodeEventProperties(Element)`
  接受命名空间感知的 GetEventPropertiesResponse 元素。
- `pullLosslessV1(Subscription, Duration, int, Credentials)` 返回
  `LosslessPullResult(String currentTime, String terminationTime, List<LosslessNotification> notifications, List<Rejection> rejections)`。
  静态入口 `decodePullMessagesV1(Element, int)` 接受 PullMessagesResponse 元素。
  调用方必须消费两份列表，拒收项 `Rejection(int index, String code)` 用线序零基下标。
- `LosslessNotification(Topic topic, String utc, String propertyOperation, List<SimpleItem> source, List<SimpleItem> key, List<SimpleItem> data)`。
  `SimpleItem(String name, String value)` 原样保存每个 tt:SimpleItem。缺失时间和操作为 null，
  显式空串为空串。保留 XML 解码后的大小写、空白、顺序、重复项和空值，不经 Map、布尔转换或排序。
- `Topic(String raw, List<TopicSegment> segments)` 保留表达式及逐段
  `TopicSegment(String prefix, String namespaceUri, String localName)`。
  `localPath()` 按原大小写拼接本地段名。`namespaceUri()` 仅在所有段解析到相同 URI 时有值。
  首段按实际绑定解析。后续省略的前缀继承上段的主题空间，显式前缀在表达式所在节点解析。
  主题能力以 wstop:TopicSet 下 wstop:topic 标记的路径为准，不读取远程 schema。
- `EventProperties.resolve(Topic)` 返回 Topic，已绑定的 URI 不改写。
  只有该实例实际确认同一路径、各层 tns1 绑定一致且无同路径冲突时，
  才补全未绑定的 tns1 为 `http://www.onvif.org/ver10/topics`。
  其他未确认的 URI 保留 null。消费方须同时核实
  `supports(String namespaceUri, String localPath)`、规范 URI 和完整路径，
  把能力与本代订阅绑定，能力不可跨订阅共享。
- 可选 Data 扩展名 NotificationId、NotificationScope、EventId、CorrelationScope、
  Sequence、SequenceScope 分别提供 sourceNotificationId()、sourceNotificationScope()、
  sourceEventId()、correlationScope()、sourceSequence()、sequenceScope()。
  每项仅在唯一出现时返回原文，重复或缺失返回 null。
  `hasAmbiguousMetadata()` 指出六项中任一重复，平台整条拒绝，禁止选最后一个值或切换策略。
  这些名称沿用现有设备 Sequence、EventId 并约定可选扩展，不能据此推定每台设备具备可靠范围。
  可信性、计数复位边界、策略及缺字段拒绝由已审核的登记适配器决定。
  不从 SOAP MessageID、接收时刻、订阅地址或拉取次数补值。

## 拒收和验收

| 输入或派生动作 | SDK 验收与平台交接 |
|---|---|
| pull.xml | E04、E10、E22、E23。两条规范主题，重复 Rule 与 Zone 各两次。XML 布尔空白、时区、九位精度、前导零及六个扩展值均不改写。第二条无标识不补造 |
| properties-shadow.xml 与 pull-boundaries.xml | E08、E17、E22、D12。嵌套重绑定、不同 URI 同路径不得授予缺省别名。依次验证未绑定 tns1、显式异 URI、中段错 URI、缺操作、两值、Deleted、非法布尔和重复序号。保留原文供平台分类 |
| pull.xml 单条分别扩展到 Source/Key 64、Data 128、单名或值 256 Unicode 码点、主题 8 段及 512 码点，再各加一 | E23、D12。边界全保留。超过任一项返回 OVERSIZE，拒收整条且不影响合法相邻项。主题预算同时覆盖表达式和 URI/本地路径。响应数超过 MessageLimit 或传输超过 256 KiB 时整批失败，不截取前缀 |
| 重复节、缺项、不可表达的子元素、异空间冒名、伪造嵌套结构 | 无法还原的通知返回 LOSSLESS_INPUT_UNAVAILABLE。明显认证键或凭据 URI 返回 SOURCE_DRIFT。回执与诊断不含原数据 |
| 旧 SDK 和旧调用对照 | 先用相同文档证明原模型丢失重复项、主题绑定、缺操作与空串差异及超限信号。再验证原临时调用保持旧响应和错误语义，不将旧数据当作无损输入 |

V1 平台只使用 RuleEngine/CellMotionDetector/Motion 的 IsMotion 与 VideoSource/MotionAlarm 的 State。
Changed 和 Initialized 只接受一个按 XML Schema 空白规则折叠后的 true、false、1、0。
Deleted 不带属性值。身份项规范排序和去重策略、Zone 诊断白名单、状态写入及租约由平台验证。
SDK 保留必要原文，不替代平台验收。本阶段仅 JDK 17 内存 SOAP 与候选客户端定向验证。
回退先停系统采集、隔离失效代次、释放任务与订阅，然后撤回适配改动并恢复平台原 0.1.2 制品。
