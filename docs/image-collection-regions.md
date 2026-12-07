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

每次提交整体替换，传 `bindings:[]` 明确清空；修订号或目录版本变化返回 HTTP 409，重新读取后再编辑。保存后业务立即读取数据库，无需重启；同库副本由数据库原子更新防止覆盖。设备映射是单站点全局业务设置，不是组织级授权。仅首次保存之前读取同版本旧配置；已保存空配置不会回退；目录升级后旧映射不自动沿用，应由管理员重新核对/保存。历史任务不随新设置更改。

旧 SQLite 库由启动迁移增量创建；MySQL / PostgreSQL 在 1.0.19 基础上应用存储对应的 `1.0.20-image-collection-region-settings.sql`。只有设置修订初始行，没有演练设备或用户写入。

合成复跑：本项目测试配置下运行
`mvn -pl voglander-web -am -Dtest=ImageCollectionRegionalFlowIntegrationTest,ImageCollectionRegionSettingsControllerTest -Dsurefire.failIfNoSpecifiedTests=false test`。
回放区划选择 → 区划内候选 → 创建任务 → 区划筛选历史；包含设置生效、并发覆盖保护、清空、历史不变、跨用户隔离和重复请求。集成测试使用测试库事务回滚，不访问媒体或生产数据库。
