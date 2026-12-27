# GB28181 主动报警接收上下文 V1

2026-12-26 第二次冻结，补充原生 TCP 接收边界与 Spring 代理分发。提供方 Sip-Proxy 基线 5a9483615b7a1a8008ab39de58e1571ec9730ba7，消费方 Voglander 基线 0e5577d85bf89418ec7548b9061cf9e3160aef92。适用 GB/T 28181-2016 和 2022 附录 A.2.5.3 的共同字段。仅同 JVM 服务端入口。平台持有业务登记、时区、授权、去重及事务，协议库不决定事件是否入账。

## 合成输入与时序

使用 IPv4 文档地址及合成设备号。设备 A 的 SIP From 用户为 `34020000001110000001`，平台为 `34020000002000000001`。沿用 SIP/2.0，请求 URI 为 `sip:34020000002000000001@192.0.2.1:5060`，Via TCP（UDP 对照）携带各请求独立的 branch。每个请求含 From 及 tag、To、Call-ID、CSeq、Max-Forwards 和按字节计算的 Content-Length。REGISTER 另含 Contact、Expires 秒数，To 为设备。MESSAGE 的 To 为平台，Content-Type 为 Application/MANSCDP+xml，固定正文按 UTF-8 读取。

1. A 发 REGISTER，Expires 3600，Call-ID `a@192.0.2.2`，CSeq 1。沿用 401 Digest 挑战。A 在同一实际 TCP 连接上使用同一发送者和 Call-ID、增加 CSeq，携带本次 Authorization。挑战 60 秒内有效，仅消费一次。凭据由供应器校验，不在输入样例中保存。拒绝仍回 403，成功仍回 200 并按 REGISTER、ONLINE 顺序转发。无口令兼容放行不能产生可信代次。
2. 仅供应器明确核验且挑战与连接均匹配的注册可以建立新的随机 UUID 代次。有效期从认证 REGISTER 接收起算。平台收到注册回调，完成登记事务并确认原始设备与通道归属后，在该代次上一次性绑定不可变快照的查找函数。函数只查本机内存，入参为 XML DeviceID，不等待数据库或远端。未完成时只能走旧告警。禁止延后按同名设备重新解析。
3. 设备发 MESSAGE，Call-ID `alarm@192.0.2.2`，CSeq 1 MESSAGE，正文见 `alarm.xml`。接收边界取服务端 TCP 输入流首次读到本帧首字节的时刻。实际 Socket 的读取在交付 RI Pipeline 前固定 UTC 时刻、本进程顺序、同连接代次和当时已发布的不可变查找引用。跨读取分片沿用首片，合并读取按帧起始字节排序。RI 解析后严格对应本帧与同一个请求对象，再在 SDK 执行器投递前提取 XML 字段、调用已冻结的查找函数至多一次并固定绑定。禁止解析时重新选择登记或补用入队后发布的绑定。异步暂停 3 秒、重传、换代不能改写原快照。原 200 应答仍在旧业务回调前，超时和重传沿用 SIP 栈，SDK 不重试业务写入。Call-ID、CSeq、From tag、SN、节点和地址都不能单独证明归属。
4. 重新注册（含同连接重新鉴权）产生新代次，旧引用不可重新绑定。成功注销 Expires 0 只发既有 OFFLINE，撤销已有代次。同一发送者的待决认证分别跟踪。成功注销立即永久撤销原代次，后续注册被拒不能提前解除此前注销的保护或恢复注销代次。已生效的新代次不受早到晚执行的旧注销影响。连接更换、关闭、过期、平台主动失效、进程关闭或重启后旧引用无效。平台在换代或通道退役时主动失效，并在写事务中再次校验登记与版本。旧快照不能写入新身份，新核验和新绑定后新通知可用。
5. UDP、非默认或不可辨连接、复用地址、错设备或挑战、缺口令、未绑定、冲突、过期、绑定器异常均不给出有效绑定。只支持 JAIN-SIP RI 1.3.0-91 默认 OIO、可重入监听器、无 TCP 解析后线程池、SDK 监听端接收且已安装输入流观察器的直接 TCP 连接。SipLayer 在存在观测器时自动装配。自定义网络层、未观测 Pipeline、无法对应字节或请求、丢失证据或积压上限触发时，不能使用解析时刻或当前绑定代替首收证据。代理复用、不能区分的上游历史重放、未完成新核验的设备不属于可信来源。对无证据的输入，平台拒绝 V1 并异步记录脱敏诊断。旧通知继续走原分发，任何异常均不重复调用旧告警。
6. `alarm-other.xml` 只有顶层类型且方式为 2，不补出嵌套类型。`alarm-ambiguous.xml` 有两个 DeviceID，不提供可信上下文。历史 Response 不进入主动通知。快照只取单值白名单字段，保留原始十进制文本和纳秒时间，缺失值为空。描述未绑定，凭据、原始报文和自报登记字段不进入快照。平台只接纳方式 5 且嵌套类型 2，普通来源固定 gb1。发送相同有效样例两次时 SDK 不做业务去重，由平台只提交一次。

## 兼容 Java 接口

候选使用 JDK 17 和 `io.github.lunasaw` 下的 `sip-common`、`gb28181-common`、`gb28181-server`、`gb28181-client`、`gateway-core`、`gateway-gb28181`、`sip-gateway-spring-boot-starter`，版本均为 `1.8.13-event-v1-SNAPSHOT`。本地隔离安装，交接时另列 jar 摘要。升级时整组对齐，模拟器和旧监听器无需修改。回退时平台恢复原适配及整组 1.8.10，关闭依赖可信上下文的 V1 写入，保留旧告警。

`io.github.lunasaw.sip.common.service.ServerDeviceSupplier` 新增默认方法，原 authenticate 返回 false 映射 DENIED，true 映射 UNVERIFIED。平台有真实凭据校验时显式覆盖，三态枚举位于同包。

```java
RegistrationDecision authenticateRegistration(String userId, gov.nist.javax.sip.message.SIPRequest request)
enum RegistrationDecision { DENIED, UNVERIFIED, VERIFIED }
```

`io.github.lunasaw.gbproxy.server.api.ingress` 提供以下接口和记录。session 可用于复核当前状态。binding 为接收时返回的平台不透明不可变引用，只在本进程回调中传递。函数不可变更已绑定的身份。

```java
public interface GbRegistrationSession {
    java.util.UUID generation();
    String senderId();
    java.time.Instant receivedAt();
    java.time.Instant expiresAt();
    boolean isCurrent();
    boolean bind(java.util.function.Function<String, ?> lookup);
    void invalidate();
}

public record GbAlarmReceipt(java.time.Instant receivedAt, GbRegistrationSession session,
        String deviceId, String sn, String alarmMethod, String alarmType,
        String alarmTime, String alarmPriority, Object binding) {}
```

`io.github.lunasaw.sipgateway.core.api.BusinessNotifier` 新增 `default void notify(GatewayEvent event, Object context)`，默认调用既有单参方法一次。平台可直接覆盖双参异步入口，保留单参以处理旧事件。Register 上下文为新 session，Offline 为刚失效的 session，Alarm 为 GbAlarmReceipt。无上下文时只调用原单参。未核验的告警 session 或 binding 可为空。其他事件、GatewayEvent 六个分量、payload 和 timestampMs 的含义不变，禁止向 payload 注入内部身份。原 ServerLifecycleEvent、ServerNotifyEvent 构造器及 DeviceLifecycleListener、DeviceNotifyListener 的旧方法均保留。带上下文时仅分发一次，对未显式实现相应重载的旧目标，通过原代理直接调用旧方法，保留 Spring 异步调度和异常隔离。仅显式实现上下文重载的目标接收新调用。线程池关闭时明确拒绝，记录分发失败一次且不记成功。

## 原生 TCP 验证

按同一 alarm.xml 对照，1）解析线程暂停，把消息字节读入 RI Pipeline，经可控时钟前进三秒再发布首次绑定并解阻。接收时刻仍为原值，绑定为空。2）再读一条新消息，使用经核验的原绑定。3）在一帧中间、两帧之间分割输入，或在同一块中合并多帧，保证先前消息无法获得后来绑定。4）未经过输入观察层的 TCP、换 Socket、失序或同号重登不提供新的有效绑定。5）同时挂起注销和重登，分别先执行 200 注销和先执行 403 注册，两种顺序都不可恢复旧代。旧注销迟于成功重登执行时，新代仍可用。

## 证据

执行 `shasum -a 256 -c SHA256SUMS` 核对输入。SDK 用内存协议处理器、固定时钟和连接替身验证挑战、成功、失败、延迟、倒序、注销、重登、换连接、歧义和旧监听次数。验收与平台对照均按同一输入、候选 SHA、制品摘要和实际执行计数单独记录。网络联调与发布不在本次范围内。
