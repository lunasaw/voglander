---
name: add-menu-page
description: 在 voglander 新增一个前端页面时，配套完成「后端菜单记录 + 权限码 + 三种数据库初始化 SQL + 已有实例的安全升级」的全流程。当用户说「新增页面/菜单」「加一个 XX 管理页」「页面进不去/菜单不显示」「补菜单权限」「把页面移到另一目录」时使用本 skill。
---

# 新增页面 → 菜单 / 权限 / SQL 维护

voglander 前端 `vue-vben-admin/apps/web-antd` 运行在 **`accessMode: 'backend'`**（见 `src/preferences.ts`）。
∴ **菜单与可访问路由完全由后端 `tb_menu`（经 `tb_role_menu` 按登录角色过滤）驱动**，本地
`router/routes/modules/*.ts` 路由文件在 backend 模式下**不驱动菜单**。

**只写前端路由文件 / Vue 组件，页面进不去** —— 必须在 `tb_menu` 落库并授权给角色。

---

## 何时需要本 skill

新增一个前端页面（`apps/web-antd/src/views/<area>/<page>.vue`）时，除了写组件，还要：

1. 在MySQL、SQLite、PostgreSQL 初始化 SQL 各加菜单记录（目录可选 + 页面必需）。
2. 给页面挂权限码（沿用约定，可空）。
3. 把记录授权给角色（插在 admin 自动授权语句**之前**即自动获权）。
4. 已有实例不会重播 seed；按目标数据库做可审阅、可重复执行的增量迁移，不扫描或直接修改未知 app.db。

---

## 已有入口改分组

只改变既有菜单的 `parent_id` 和需要调整的顺序，保留 ID、组件、路径、菜单和按钮权限；不要为了目录变化新建重复菜单或破坏书签。Voglander 的“设备管理 → ONVIF 设备”仍使用 `/media/onvif`，独立 Lab 保持“协议验证 → ONVIF Lab”。SQLite 随应用启动执行增量迁移，MySQL/PostgreSQL 按各自方言执行。应为已经能访问该页面但缺少新目录的角色补**空权限目录**，不要自动授权同级设备页面或任何操作按钮。

验收新库默认 admin、已有库迁移重复执行、仅有原页面权限的角色三条路径。检查真实 `/system/menu/permissions` 的父子归属、旧目录中没有重复入口、浏览器点击能打开；静态路由保持同样的层次，以免开发期导航和生产不一致。仅暴露导航且保留页面内部的未配置提示，不等于启用设备发现或算法。

## 字段映射（核对自 `MenuWebAssembler#dtoToPermissionResp`，voglander-web）

后端 `tb_menu` 列 → 前端路由字段：

| `tb_menu` 列 | 前端字段 | 说明 |
|---|---|---|
| `menu_code` | （管理后台用）| `uk_menu_code` 唯一，**全表不可重复** |
| `menu_name` | `name` + `meta.title` | 填 **i18n key**（如 `protocolLab.menu`），不是中文字面值 |
| `permission` | `authCode` | 前端权限码；目录留空，页面/按钮填 `Area:Entity:Action` |
| `path` | `path` | 路由路径，与前端路由文件一致 |
| `component` | `component` | 见下方「component 解析规则」 |
| `menu_type` | — | **1=目录 2=菜单(页面) 3=按钮** |
| `parent_id` | `pid` | 目录的 id；顶级目录填 0 |
| `sort_order` / `meta.order` | 排序 | 目录用 `meta.order`（9995/9996…），页面用 `sort_order` |

### component 解析规则（核对自 `generate-routes-backend.ts` → `normalizeViewPath`）

- `pageMap = import.meta.glob('../views/**/*.vue')`，key 归一化时**去掉 `/views` 前缀**。
- 后端 `component` 经同一归一化 + 补 `.vue` 后匹配 pageMap。
- ∴ Vue 文件 `views/protocol-lab/index.vue` → 后端 `component` 写 **`/protocol-lab/index`**（不带 `.vue`，不带 `views`）。
- **目录**（menu_type=1）`component` 留空字符串 `''`：自动套 `BasicLayout`。
- 匹配不到 pageMap → 前端 console 报 `route component is invalid` 并回退 not-found（这是页面白屏/404 的根因，先查这里）。

---

## 三份初始化 SQL 要保持语义一致

| 文件 | 数据库 | meta 写法 | 备注 |
|---|---|---|---|
| `sql/voglander.sql` | MySQL（生产） | `JSON_OBJECT('title', 'x.y', ...)` | DBA 手动执行；DROP TABLE 破坏性 |
| `sql/voglander-sqlite.sql` | SQLite（开发/测试） | JSON 字符串 `'{"title":"x.y"}'` | **构建期由 `voglander-repository/pom.xml` 拷进 classpath `db/`** |

| `sql/voglander-postgresql.sql` | PostgreSQL | 按文件现有 `::json` 写法 | 新库 seed，已有实例另用迁移 |

> 三文件的菜单、权限码及角色授权**语义一致**，适配各自 SQL 方言。`menu_code` 全表唯一。

### 插入位置（关键）

核对目标数据库的真实授权语句及执行顺序。种子可能按角色、ID 列表或状态过滤；不能假定把记录放在某一段之前就一定获权。特别是按钮权限与页面权限需要分别核对。默认只给明确应有权限的角色。

### id 取值

避免与现有冲突。已用区段：`1/2/9/10`(顶级)、`101/102`(dashboard)、`2xx`(system)、`3xx`(media)、`4xx`(protocol-lab)、`5xx`(device)、`9xx`(project)、`2xxxx/3xxxx`(按钮)。
新顶级目录取实际空闲的百位段。先在三份 seed 和已有迁移里核对 ID、菜单编码和权限码；已有页面改分组保留原 ID，不重新分配。

---

## 操作流程（照做）

### 1. 确认前端产物已就位
- Vue 组件：`apps/web-antd/src/views/<area>/<page>.vue`
- i18n：`apps/web-antd/src/locales/langs/{zh-CN,en-US}/<ns>.json`（`import.meta.glob` 自动加载，零注册）
- `menu_name` 用的 i18n key 必须在上面 json 里存在。

### 2. 编辑三份 SQL 并核对授权

MySQL（`sql/voglander.sql`）：
```sql
INSERT INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta)
VALUES
(<DirectoryId>, 0, '<Area>', '<ns>.title', 1, '/<area>', '', '<icon>', <order>, 1, '',
 JSON_OBJECT('icon', '<icon>', 'order', <order>, 'title', '<ns>.title', 'hideInMenu', false)),
(<PageId>, <DirectoryId>, '<Area><Page>', '<ns>.menu', 2, '/<area>/<page>', '/<area>/<page>', '<icon>', 1, 1, '<Area>:<Entity>:Query',
 JSON_OBJECT('icon', '<icon>', 'title', '<ns>.menu', 'hideInMenu', false));
```

SQLite（`sql/voglander-sqlite.sql`，同记录、JSON 字符串、`INSERT OR IGNORE`）：
```sql
INSERT OR IGNORE INTO tb_menu (id, parent_id, menu_code, menu_name, menu_type, path, component, icon, sort_order, status, permission, meta)
VALUES
(<DirectoryId>, 0, '<Area>', '<ns>.title', 1, '/<area>', '', '<icon>', <order>, 1, '',
 '{"icon": "<icon>", "order": <order>, "title": "<ns>.title", "hideInMenu": false}'),
(<PageId>, <DirectoryId>, '<Area><Page>', '<ns>.menu', 2, '/<area>/<page>', '/<area>/<page>', '<icon>', 1, 1, '<Area>:<Entity>:Query',
 '{"icon": "<icon>", "title": "<ns>.menu", "hideInMenu": false}');
```
> 单页面也可不建目录，直接一条 menu_type=2、parent_id=0、path 指页面、component 指 vue（参考 About 菜单 id=10）。

PostgreSQL 以目标文件现有的 `JSON` / `::json` 和冲突处理方式为准；同样补明确角色授予。

### 3. 已有实例走增量迁移

`SqliteSchemaInitializer` 只给空库建表并播种。给已有库新增菜单，请在 `sql/migration/{mysql,sqlite,postgresql}/` 按本次发布范围维护增量脚本，对目标菜单及角色做幂等迁移；先在新建库和隔离的已升级备份各运行一次。不要执行带 DROP TABLE 的初始化脚本，也不要删除、遍历或就地更改来历不明的数据库。

### 4. 验证

将 `VOG_TEST_DB` 指向本次隔离 SQLite 数据库的绝对路径。下面 ID 按本轮实际记录替换。
```bash
sqlite3 -readonly -header -column "$VOG_TEST_DB" "SELECT id,parent_id,menu_code,menu_name,menu_type,path,component,permission FROM tb_menu WHERE id IN (500,501);"
sqlite3 -readonly "$VOG_TEST_DB" "SELECT count(*) FROM tb_role_menu WHERE menu_id IN (500,501) AND role_id=1;"  -- 应=2
```
前端：重新登录（菜单在登录时拉取）→ 左侧出现新菜单 → 点进不报 `route component is invalid`。

---

## 检查清单

- [ ] Vue 组件 + 两份 i18n json 已就位，`menu_name` 的 i18n key 存在
- [ ] MySQL、SQLite、PostgreSQL 都有对应记录与授权
- [ ] 角色授权语句覆盖新页面与按钮权限，并用无权限账号验证拒绝
- [ ] `menu_code` 全表唯一、id 不冲突
- [ ] `component` = vue 路径去 `/views` 去 `.vue`；目录 component 为空
- [ ] 新库与目标已有库的隔离副本均验过；旧库通过增量迁移
- [ ] sqlite 验证：菜单 2 行、role_menu role_id=1 命中
- [ ] 重新登录后菜单可见、页面可进

## 常见坑

- **菜单不显示**：backend 模式必须落 `tb_menu` + 授权；只改前端路由文件无效。
- **改了 seed 但本地还是没有**：已有实例不重播 seed，走第 3 步增量迁移。
- **页面白屏 / not-found**：`component` 路径写错（带了 `.vue`/`views`，或 vue 文件名不匹配 glob）。看浏览器 console `route component is invalid`。
- **menu_name 显示成 `protocolLab.menu` 原文**：i18n key 不存在或 json 未加载。
- **三种数据库不一致**：用各自方言、核对权限关系，不以 SQLite 结果代替 PostgreSQL/MySQL。
