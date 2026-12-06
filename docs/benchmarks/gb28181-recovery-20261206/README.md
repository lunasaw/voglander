# GB28181 播放恢复与录像缺口

## 已实测
- 隔离测试环境，实际 Voglander / ZLM / Redis，使用 GB Lab 合成 H.264 640×360 画面。前端 #37 的生产构建在 Chromium 正式通道页面上验收。
- 停止模拟摄像头推流，浏览器自动请求恢复：新 SIP Call-ID，恢复实际出画，不刷新页面。
- 停止 ZLM 进程 7 秒后重启。该阶段第二次自动恢复请求建立新 SIP 会话，重新解码 640×360 视频。
- 停播后，时间轴返回 3 个已完成片段及 4 段覆盖缺口；浏览器实际解码了历史 MP4。缺口包含查询窗口首尾，不表示发生过 4 次故障。
- Java 8 项本地用例：签名回放、真实 H.264 文件时间轴（不使用 mtime）、异常文件拒绝展示推测缺口、稳定流热路径、旧对话收尾与探活未知不误判。前端 5 项定向测试和完整类型检查通过。

## 复跑
1. 使用隔离数据库、Redis、ZLM 和 Lab GB 模拟设备（参考 `scripts/lab-e2e`）。启动真实 ZLM，使用 `zlm-product` 节点 ID，启用 `voglander.cloud-recordings.enabled` 并挂载可写测试目录。
2. 用模拟器 REGISTER/Catalog 注册真实 SIP 设备，确认其通道可从正式设备页点播。前端生产构建与后台使用同源反向代理；端点为首个 `/api` 用作前端代理前缀。
3. 让隔离启动脚本监听一个只属于本次运行的文件：被写入后停止该 ZLM 进程、等待 7 秒、使用同一配置重启；不要用于生产或通过端口转发的环境。
4. 设置 `VOG_ISOLATED_RECOVERY_TEST=1`、`VOG_BASE_URL`（回环地址）、`VOG_FRONTEND_PROJECT`（Playwright 依赖目录）、`VOG_ZLM_RESTART_MARKER`、`VOG_ADMIN_PASSWORD`（测试），运行 `node scripts/lab-e2e/gb28181-recovery-browser.mjs`。

## 范围
没有验证真机、NAT、ONVIF 浏览器自动恢复或生产录像存储故障。日志只包含试验步骤，不包含访问令牌。
