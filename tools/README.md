# Handoff SHA Verification Tool

离线校验工具，用于验证交付评论中的候选 SHA 是否与 PR head 匹配。

## 用法

```bash
# 从文件读取
python3 verify_handoff_sha.py <expected_sha> <comment_file>

# 从 stdin 读取
cat comment.txt | python3 verify_handoff_sha.py <expected_sha> -
```

## 退出码

| 退出码 | 含义 |
| --- | --- |
| `0` | SHA 匹配 |
| `1` | 缺少 `候选 SHA:` 标记，或标记后没有值 |
| `2` | SHA 格式非法：不是完整的 40 位十六进制（含 39/41 位、黏连文字、非十六进制字符） |
| `3` | SHA 不匹配 |
| `4` | 出现多个不同且均合法的 SHA |
| `5` | 参数错误或输入不可读 |

## 校验规则

- **整字段校验**：标记后的值必须恰好是 40 位十六进制，不做截取。39 位、41 位、`<40 位十六进制>xyz` 这类黏连值全部按退出码 `2` 拒绝。
- **全部字段校验**：正文中每个 `候选 SHA:` 字段都会被校验。合法值与非法值并存时，整体按退出码 `2` 拒绝；多个合法值不一致时按退出码 `4` 拒绝。
- **合法分隔符**：字段两侧的空白、换行以及常见中英文标点（如 `` ` ``、`**`、`|`、括号、句号）会被视为分隔符并从字段边缘去除；去除后仍必须恰好是 40 位十六进制。
- **字段终止**：字段在空白、换行或反斜杠转义（如 shell 示例中的 `\n`）处结束。紧跟 40 位值之后的字母或数字视为黏连，按退出码 `2` 拒绝。
- **大小写不敏感**：大写、小写、混合大小写视为同一 SHA。
- **输入通道**：文件与 stdin 行为一致。
- **不回显**：错误信息不包含评论正文或候选值，只报告错误类别。

## 示例

```bash
# 成功案例
printf '待验收 | Refs #189 | 候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614\n' | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出: OK: SHA verified (b9f67bfc...)
# 退出码: 0

# 失败案例：41 位（多一个字符）
printf '候选 SHA: b9f67bfcbe658caa7024e32515d68ec0dc577614a\n' | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出到 stderr: ERROR: Invalid candidate SHA format (expected exactly 40 hexadecimal characters)
# 退出码: 2

# 失败案例：SHA 不匹配
printf '候选 SHA: 0123456789abcdef0123456789abcdef01234567\n' | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出到 stderr: ERROR: SHA mismatch (expected: b9f67bfc...)
# 退出码: 3

# 失败案例：缺少标记
printf 'Some text without marker\n' | \
  python3 verify_handoff_sha.py b9f67bfcbe658caa7024e32515d68ec0dc577614 -
# 输出到 stderr: ERROR: Missing '候选 SHA:' marker or SHA field
# 退出码: 1
```

## 测试

```bash
# 单元测试
python3 -m unittest -v test_verify_handoff_sha.py

# 端到端 CLI 测试（子进程，验证退码与输出流）
python3 -m unittest -v test_verify_handoff_sha_cli.py

# 全部测试
python3 -m unittest discover -v -p 'test_*.py'
```

## 特性

- 纯 Python 3 标准库实现，无外部依赖
- 支持文件和 stdin 输入
- 严格 40 位十六进制整字段校验
- 合法分隔符与大小写不敏感
- 多字段冲突检测
- 错误信息不回显评论正文

## 限制

- 仅本地校验，不调用 GitHub/HiFox API
- 不执行任务派发、合并或部署操作
- 仅用于人工审阅前的快速验证
