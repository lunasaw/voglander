# Handoff SHA Verification Tool

离线校验工具，用于验证 HiFox 交付评论中的候选 SHA 是否与 PR head 匹配。

## 用法

```bash
# 从文件读取
python3 verify_handoff_sha.py <expected_sha> <comment_file>

# 从 stdin 读取
cat comment.txt | python3 verify_handoff_sha.py <expected_sha> -
```

## 退出码

- `0` - SHA 匹配
- `1` - 缺少标记或 SHA 字段
- `2` - SHA 格式非法
- `3` - SHA 不匹配
- `4` - 发现多个冲突的 SHA
- `5` - 参数错误

## 示例

```bash
# 成功案例
echo "待验收 | Refs #189 | 候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614" | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出: OK: SHA verified (b9f67bfc...)
# 退出码: 0

# 失败案例：SHA 不匹配
echo "待验收 | Refs #189 | 候选 SHA: a1234567890123456789012345678901234567890" | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出到 stderr: ERROR: SHA mismatch (expected: b9f67bfc..., found: a1234567...)
# 退出码: 3

# 失败案例：缺少标记
echo "Some text without marker" | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出到 stderr: ERROR: Missing '候选 SHA:' marker or SHA field
# 退出码: 1
```

## 测试

```bash
# 运行单元测试
python3 test_verify_handoff_sha.py

# 详细输出
python3 test_verify_handoff_sha.py -v
```

## 特性

- 纯 Python 3 标准库实现，无外部依赖
- 支持文件和 stdin 输入
- SHA 大小写不敏感
- 识别中英文冒号 (`:` 和 `：`)
- 检测多个冲突的 SHA
- 完整的 40 位十六进制 SHA 验证
- 不回显原评论内容

## 限制

- 仅本地校验，不调用 GitHub/HiFox API
- 不执行任务派发、合并或部署操作
- 仅用于人工审阅前的快速验证
