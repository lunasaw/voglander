# 内置离线行政区划：来源、范围与替换方式

`offline-seed-v1` 无需高德 Key、网络、设备或设备绑定。当前内置覆盖修订
`offline-seed-v1-coverage-r2` 共 **89 条**（34 个省级、3 个地级、52 个县级）。包含全国省级根，
重庆市下完整 37 个区县；其它地区只含省级根和表中的既有精选市、区，**并非全国市县全量**。
它只提供名称、六位码、层级和父级，不含设备、地图坐标、路由、边界、街道或个人数据，不产生任务访问权限。
JSON 的 `asOf=2026-12-08` 是目录组版日期，不等于各来源发布日期。旧 `offline-seed-v1.json` 的
22 条、名称及父子关系保持不变，新版是在原命名空间只增不减地加覆盖。API 继续返回
`regionVersion=offline-seed-v1`，避免旧绑定在升级时被视为空，历史任务不做回写；翻页游标校验
新的快照 SHA-256，不复用旧范围的游标。如果使用新覆盖范围创建了任务／绑定，不应直接切回不含相应代码的旧程序。

| 选取范围 | 六位码 | 核对出处 |
|---|---|---|
| 34 个省级根，包含重庆市及港澳台 | 各省级法定六位码 | [香港中联办的省级构成说明](https://www.locpg.gov.cn/2022-06/07/c_1211652713.htm)、[国家市场监管总局存档规范中的省级编码附录](https://www.samr.gov.cn/cms_files/filemanager/samr/www/samrnew/samrgkml/nsjg/bgt/202106/W020211123556931855182.pdf#page=8)；澳门用[交通运输部最新附表所示 820000](https://big5.mot.gov.cn/gate/big5/xxgk.mot.gov.cn/2020/jigou/zhghs/202006/P020241118605511168113.pdf#page=80)，不采用旧地理信息扩充码 910000 |
| 重庆市与 37 个县级建制 | 500000，下辖如渝中 500103、两江新区 500157 | 用[重庆市民政局公布的 2025 年 12 月区划资料](https://mzj.cq.gov.cn/zwgk_218/zfxxgkml/tzgg/202601/t20260119_15332641.html)核对区县名称与六位码，同[市政府区县目录](https://www.cq.gov.cn/zjcq/sqgk/cqsq/202601/t20260125_15350959.html)比对 37 项；[2025 年法定变更通告](https://mzj.cq.gov.cn/zwgk_218/zfxxgkml/tzgg/202512/t20251205_15215632.html)明确两江新区、废止原江北 500105 与渝北 500112，不纳入已撤销项或统计“市辖区”汇总代码 |
| 北京市、东城区、朝阳区 | 110000 / 110101 / 110105 | [北京市民政局《2025年北京市行政区划名称和行政区划代码》，2026-01-26](https://mzj.beijing.gov.cn/art/2026/1/26/art_9984_690896.html) |
| 上海市、黄浦区、徐汇区、浦东新区 | 310000 / 310101 / 310104 / 310115 | [上海市民政局《上海市行政区划代码》，2026-07-27](https://mzj.sh.gov.cn/MZ_zhuzhan1539_0-2-8-1459/20260727/535996b5abd045baac0c65552f4527d9.html) |
| 广东省，广州／荔湾／越秀／天河，深圳／罗湖／福田／南山，佛山／禅城／南海 | 440000 / 440100 / 440103 / 440104 / 440106 / 440300 / 440303 / 440304 / 440305 / 440600 / 440604 / 440605 | [湛江市教育局公开文件所附六位事实代码，页 12](https://www.zhanjiang.gov.cn/attachment/0/52/52555/1423503.pdf#page=12)；分别用[广州市计量行政区域表，页 32](https://scjgj.gz.gov.cn/attachment/7/7110/7110110/8333134.pdf#page=32)和[深圳地方标准 DB4403/T 533—2024 附录 A](https://amr.sz.gov.cn/attachment/1/1512/1512920/11806493.pdf#page=14)交叉核对广州／深圳样例 |
| 海南省、五指山市、定安县 | 460000 / 469001 / 469021 | [人力资源社会保障部中国人力资源市场网公开代码栏](https://chrm.mohrss.gov.cn/%E6%B5%81%E5%8A%A8%E4%BA%BA%E5%91%98%E4%BA%BA%E4%BA%8B%E6%A1%A3%E6%A1%88%E7%AE%A1%E7%90%86%E6%9C%8D%E5%8A%A1%E6%9C%BA%E6%9E%84%E4%BF%A1%E6%81%AF/%E6%B5%B7%E5%8D%97%E7%9C%81%E6%B5%81%E5%8A%A8%E4%BA%BA%E5%91%98%E4%BA%BA%E4%BA%8B%E6%A1%A3%E6%A1%88%E7%AE%A1%E7%90%86%E6%9C%8D%E5%8A%A1%E6%9C%BA%E6%9E%84%E4%B8%80%E8%A7%88%E8%A1%A8/) |

以上为独立选取、手工核对的**有限的法定名称／代码事实**，没有复制政府文件的表格表达、页面、地图或成套数据库。以[民政部令第 79 号](https://www.moj.gov.cn/pub/sfbgw/flfggz/flfggzbmgz/202512/t20251204_528920.html)的法定编码与公布规则校对分层，[《中华人民共和国著作权法》第五条](https://www.ncac.gov.cn/xxfb/flfg/flfg_532/202103/t20210309_50530.html)为官方文件和事实排除的依据。不是任何官方站点对整页、整库内容再分发的许可，也不是法律意见。

## 与高德对齐到哪一层

六位区县及以上行政区划代码采用相同键的语义；直辖市没有虚构的“市辖区”节点，省直管县可直接挂省。行政区划更新、门户口径、高德层次或查询时点不同时可以不同。线上候选须与**当前本地版本**核对，不把供应商新增／旧码、街道（高德文档中继承区县 adcode）或开发区别名自动变成持久化区划。如部署方无授权 Key，不影响本地省、市、区检索。不要从高德在线响应或[高德编码表](https://lbs.amap.com/api/webservice/download)填充离线缓存。[高德行政区查询说明](https://lbs.amap.com/api/webservice/guide/api/district)。

## 全国市县全量需要部署方导入

`yescallop/areacodes` 的 [固定提交](https://github.com/yescallop/areacodes/tree/e2c2b2e1fb4ce1fb76e879aa0b80e229adaf950c) 把该项目的整理成果标作 CC0，并明确 [2025 年数据来自国家地名信息库](https://github.com/yescallop/areacodes/blob/e2c2b2e1fb4ce1fb76e879aa0b80e229adaf950c/README.md)。该提交的 [采集脚本](https://github.com/yescallop/areacodes/blob/e2c2b2e1fb4ce1fb76e879aa0b80e229adaf950c/tools/fetch_mca_data.py) 从国家地名信息库返回的最多三级树取值，补齐六位码，另为源中代码未提供的台湾省加 710000。[CC0 §4](https://creativecommons.org/publicdomain/zero/1.0/legalcode.en) 不替源方授予第三方权利；核查未能找到上游站点的整库再分发许可。因而**不内置该全量文件**，现有适配脚本也不从网站联网拉取。经部署方验证准许使用、保存和传输后，可用已有管理指引启动载入本地只读版本目录，包含 `version`、`asOf`、公开出处 `publicationUri` 和真实许可／审批依据 `reuseReference`，建议强制固定 SHA-256。

已在隔离环境用当前适配器校验固定输入 2025-12-31、输入 SHA-256 `73520f533c8e3f1aadb3bb55166656a491fb1e7703b2e2172e5694ec8845bab0`，转换输出 3,212 条（省级 34、地级 333、县级 2,845；省直管县 32），输出 SHA-256 `cc0426b5055258e73bf0dfe725d4c453b65088e86aa357d326ef5ba6de63ab6c`。这是**该整理件的计数**，不能称高德或官方数据库全量。港／澳／台在该整理件只有各一条省级项；无辖区、乡镇、街道或村级码，无地理边界。没有底图或几何数据，不影响按已录入的行政编码筛选。

运行离线静态校验：`python3 scripts/tianyan-db/smoke-offline-region-seed.py`。该测试不需要网络或地图密钥；运行时和浏览器的无 Key 验收由对应模块负责。

## 站点区划核验和分区查询

设置 `voglander.administrative-regions.enabled=true` 并重启后，启用两个只读接口。默认关闭。
两者要求有效的 Bearer 和启用中的站点管理员。禁用此开关并重启即可撤回接口，无须迁移或恢复表。
旧版地图、目录、绑定和任务入口的配置与行为保持原样。

### 核对当前目录

`GET /api/v1/administrative-regions/coverage` 返回同一份启动快照的版本、装载身份、审核结果、来源摘要、
层级摘要和省市县计数。`missingProvinceCodes` 列出缺失的省级根，`mainlandWithoutDistricts` 列出已提供但缺县级节点的大陆省级根。
结果按六位代码排序。直辖市及省直管县沿用真实父级。响应省略站点文件路径、授权凭据和审批链接。

启用站点目录审核时，沿用共享加载器的 `region-catalog-review-required`、来源、站点使用依据和输入文件摘要校验。
它先核对实际文件与审核记录。审核模式加载失败仍会阻止应用启动。新接口另外读取独立批准的年度清单，
所有预期值均在 `voglander.administrative-regions` 下，摘要采用小写十六进制 SHA-256。

| 配置项 | 独立审核输入 |
|---|---|
| `expected-version` | 原始版本，区分大小写 |
| `expected-source-sha256` | 审核通过的 publicationUri 字符串 UTF-8 字节，不追加换行 |
| `expected-catalog-sha256` | 审核通过的文件原始字节，包含名称和站点使用依据 |
| `expected-hierarchy-sha256` | 以六位代码升序排列全量记录。每行是代码、父级代码、层级，字段间用 TAB，末尾用 LF，根的父级为空。层级沿用 PROVINCE、CITY、DISTRICT。按 UTF-8 计算 |

`BUILT_IN` 表示内置样本，`UNREVIEWED` 表示站点文件未启用强制审核，`NOT_PINNED` 表示审核已绑定但独立清单缺少预期值。
四项完全一致、34 个省级根符合清单且大陆各省级根均有县级条目时为 `MATCHED`，否则为 `MISMATCH`。
`MATCHED` 只证明与所给清单一致。禁止用待检接口的输出反填独立清单。正式覆盖范围需另核对应年度的全部父子关系、
缺项和适用地区，使用与再分发权限分别核实。项目仍只提供上文的有限内置数据。

### 按当前区划查询设备和机位

`GET /api/v1/administrative-regions/inventory` 要求同时启用设备地图与图像采集，并核实当前有效的
`Image:Collection:Create` 授权。查询参数仅允许 `regionCode`、`regionVersion` 和 `catalogIdentity` 各一次。
代码传当前目录内的六位字符串，后两项从 coverage 原样传递。覆盖结果和资产查询分开，内置样本也可查询。
版本或装载身份过期、查询期间绑定修订变化返回 HTTP 409，重新读取后再查询。无效参数返回 400，
未登录返回 401，权限不足返回 403，依赖不可用返回 503。

查询包含下级区划。地图设备来自现有 500 行窗口，保留离线设备，多个显式通道归属冲突时不为设备推断区划。
`mapWindowFull=true` 时可能有窗口外的设备。机位按原区域采集候选规则返回在线设备的在线通道，
不产生播放或采集授权。结果带目录路径与绑定修订号。已保存的其他目录身份绑定不会移植到当前目录，
旧绑定和历史任务都不回写。
