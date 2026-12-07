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
