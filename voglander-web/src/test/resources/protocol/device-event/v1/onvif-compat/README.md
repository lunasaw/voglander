# 旧版事件客户端订阅兼容输入

2026-12-26。提供方 Onvif-Proxy，消费方 Voglander 临时诊断订阅。适用于
`io.github.lunasaw:onvif-client:0.1.5-event-v1-SNAPSHOT`。本目录独立于
[系统订阅 V1 原始输入](../../device-event/v1/README.md)，沿用原生命周期 API。

合成 SOAP 取自 Voglander 的 `OnvifEventServiceTest.lifecycleRequiresDeviceEvidenceAndSeparatesOperators`，
测试文件最后修改提交 `5ce2b021f7f34f35f54637f832e08e2054f1ea48`。仅替换动态服务源为
`https://camera.invalid`，保留操作、前缀绑定、时间、原路径和应答数据。
按下表用内存传输逐条回放。执行 `shasum -a 256 -c SHA256SUMS` 核对输入，禁止访问设备。

| 应答 | 旧版调用及结果 |
|---|---|
| subscribe.xml | 在 /events 调用 subscribe，时长 120 s。直系 Events 时间成对返回，时差 120 s。目标 /subscription/1 |
| pull.xml | 在订阅地址调用 pull，等待 2 s、上限 15。旧版投影保留一条 Motion 和 IsMotion 的 true 原文 |
| renew.xml | 同地址 renew 120 s。WS-Notification 仅返回 TerminationTime，缺失 CurrentTime 仍为空。按初始设备时间计算到期差值 180 s |
| unsubscribe.xml | 同地址 unsubscribe 一次。客户端不额外重试或自动释放 |

## 命名空间与拒收

创建响应优先遵循已冻结的 WS-Notification 形式。额外兼容的历史形式仅限
`CreatePullPointSubscriptionResponse` 下有且仅有一对非空、无子元素的
`CurrentTime` 和 `TerminationTime`，两者都是直系子元素且同属
`http://www.onvif.org/ver10/events/wsdl`。时间字段顺序和前缀可变，按 URI 验证。
不接收单个 Events 时间、混合空间、异空间、重复或嵌套时间。续订响应仅识别直系
`http://docs.oasis-open.org/wsn/b-2` 时间字段。扩展中的内嵌值不能代替直系时间。
标准时间字段省略时与既有约定一致，返回空字符串，不以本机时钟补值。
设备时钟的时差、先后和租约由平台验证。

两种创建形式均须有唯一的直系 Events `SubscriptionReference` 和唯一的直系
WS-Addressing 2005/08 `Address`。仍拒绝冒名、歧义、错误主机、HTTPS 降级和
不支持的 ReferenceParameters。异常不能回显应答或地址。兼容样本中的
Motion 短名和缺失操作只适用于临时旧调用，不足以授权系统事件写入。
