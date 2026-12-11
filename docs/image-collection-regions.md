# 图像采集行政区划

图像采集与天眼共用版本化行政区划目录，不复用天眼演练机位或权限。未配置设备通道绑定时，区域机位列表为空；旧版不选区域的流程保持原样。

## 配置

由部署人员为已接入的设备与通道显式维护区划绑定，配置路径举例：

    voglander.image.collection.region-bindings-version: fixture-v1
    voglander.image.collection.region-bindings: demo-device/demo-channel=440100

以上仅为模拟环境示意。生产应配置经授权的实际区划目录，并使用真实已接入的设备与通道编号。绑定版本与当前目录版本必须一致；每个设备/通道仅允许一个绑定，最多 256 个绑定。不能从设备编号或经纬度猜测区划。地域选择不是租户授权，候选及任务历史继承对应采集权限。

新数据库含区划历史表。旧 SQLite 库由内置迁移增量创建；MySQL / PostgreSQL 升级应先应用相应的 1.0.19-image-collection-region.sql。既有任务不会回填区划。

## API

- GET /api/v1/image-collection-tasks/regions：可选 parentCode、regionVersion，返回 regionVersion 和 items。
- GET /api/v1/image-collection-tasks/regions/{regionCode}/cameras：要求 regionVersion 和采集创建权限，只列出当前范围内显式绑定且在线的设备通道。
- 创建和分页查询可添加配套的 regionCode、regionVersion。地域建任务前验证绑定；已受理的同一幂等请求仍可重放。
- 分页按创建时的实际绑定区划和祖先过滤，不动态回读当前设备位置。响应的 regionCode、regionVersion 是任务实际绑定快照。目录升级后，旧版本任务仍可在不加区划的历史中查看。
- 仍然是一条任务采一个通道；此改动不增加隐式批量任务或独立资产库的地区筛选。

## 业务设置：图像采集机位区划

站点管理员使用 `GET /business-settings/image-collection-regions` 读取候选机位规则，使用同路径 `PUT` 保存：
`{"regionVersion":"fixture-v1","revision":0,"bindings":[{"deviceId":"registered-device","channelId":"registered-channel","regionCode":"440100"}]}`。
服务端验证当前目录版本、区划、已登记设备/通道及唯一归属；离线机位允许绑定，但不会进入创建候选。该能力不发现设备、不读取网络地址，也不默认把合成天眼机位写入生产数据库。

每次提交整体替换，传 `bindings:[]` 明确清空；修订号或目录版本变化返回 HTTP 409，重新读取后再编辑。保存后业务立即读取数据库，无需重启；同库副本由数据库原子更新防止覆盖。设备映射是单站点全局业务设置，不是组织级授权。仅保留演练目录在首次保存之前读取同版本旧配置；已保存空配置不会回退；目录升级后旧映射不自动沿用，应由管理员重新核对/保存。历史任务不随新设置更改。

旧 SQLite 库由启动迁移增量创建；MySQL / PostgreSQL 在 1.0.19 基础上应用存储对应的 `1.0.20-image-collection-region-settings.sql`。只有设置修订初始行，没有演练设备或用户写入。

合成复跑：本项目测试配置下运行
`mvn -pl voglander-web -am -Dtest=ImageCollectionRegionalFlowIntegrationTest,ImageCollectionRegionSettingsControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`。
回放区划选择 → 区划内候选 → 创建任务 → 区划筛选历史；包含设置生效、并发覆盖保护、清空、历史不变、跨用户隔离和重复请求。集成测试使用测试库事务回滚，不访问媒体或生产数据库。

## 离线目录与在线核对

天眼和图像采集均使用同一版规范区划目录。内置 `offline-seed-v1` 的覆盖修订 r2 提供 34 个省级入口、重庆 37 个区县及既有重点市区，无需地图 Key、外网或设备绑定；并非全国市县全量，已有任务和设备绑定沿用原区划版本。部署方可提供版本化、许可明确的独立全量目录；不使用高德 API 批量构建离线本地库。旧演练需要固定旧数据时，显式设置 `voglander.tianyan.region-catalog-seed-enabled=false`，保持原 `fixture-v1` 目录不变。

两个控制器各自授权，均开放 `GET /regions/lookup?q=&regionVersion=&source=offline|amap`。未指定来源时只查内置或部署方本地目录。明确选择在线时仅提交已选中的规范六位行政编码，不向第三方发送用户输入文字；后端按高德官方 [区划接口](https://lbs.amap.com/api/webservice/guide/api/district) 查询该编码和一级子区划，只返回本地版本能验证的代码、层级及父子关系。不会存储供应商响应；街道继承父编码的记录不参与匹配。父区未确认或没有一个子区能被确认时仍可用离线目录。可在「业务设置 → 高德地图 → Web 服务 Key」管理路线和区划核对共用的服务端密钥（与地图 JS Web Key 和安全密钥不同），保存、轮换、清除无需重启。原有部署密钥优先，清除页面保存的密钥不会清除部署密钥。无有效密钥或供应商不可用仍能离线选区。默认只为明确核对操作启用在线能力，部署方可用 `voglander.regions.amap-lookup-enabled=false` 禁止外网区划核对。

新采集任务留存创建时区划标签和完整路径；历史按任务创建版本及当时的祖先编码检索，不用新版树替换旧路径。新版候选及创建仍仅接收当前版本。历史响应的 `regionLabel`、`regionPath` 对未采集快照的旧任务为空，不从新版猜测。天眼新任务同样固定创建时路径，旧库 SQLite 自动应用额外迁移；MySQL/PostgreSQL 开启天眼须随部署应用同方言 `1.0.21-tianyan-region-task-snapshot.sql`。


### 自管 MySQL / PostgreSQL 初始化

基础 `sql/voglander.sql`（MySQL）或 `sql/voglander-postgresql.sql` 不包含天眼可选表。启用或升级天眼时，先停止旧写入并在对应方言目录按顺序应用 `1.0.16-tianyan-demo`、`1.0.17-tianyan-fixed-fixture`、`1.0.18-tianyan-event-lifecycle`、`1.0.21-tianyan-region-task-snapshot`；新库也不能跳过这些脚本。脚本可对已初始化的天眼库重复执行，不改写旧任务。图像区划的 1.0.19/1.0.20 是独立的图像迁移；相应新库基础 SQL 已包含图像表。默认单机 SQLite 启动则自动补齐两组迁移。

### 目录身份与管理员确认

管理员读取现有设置接口后，应将返回的 `catalogIdentity`、版本及修订号一并用于非空替换。
服务端依据当前已加载的目录模式、版本及实际文件摘要核对身份。修改文件内容、来源或审核模式后，
旧绑定不参与候选；管理员需重新核对本轮设备、通道和地区，再显式保存。单纯读取不会修改修订号。
空列表按现有版本及修订号撤销绑定，无需提交身份。历史任务仍读取创建时快照。

旧数据和静态配置仅有版本字符串时，只有外部目录无法使用的保留演练版本 fixture-v1
可以继续匹配。其他旧绑定保留原记录，直至管理员显式替换，不自动迁移。客户端须支持回传
catalogIdentity 后再启用新的非空绑定。新格式记录在老版本服务上不可用；应统一升级处理绑定的实例。
