# MCP 客户端接入

## 启动应用

在项目根目录打包并启动应用。

```powershell
mvn package
java -jar target/family-repurchase-agent.jar
```

- 网页使用 `http://127.0.0.1:8080/repurchase-demo/index.html`。
- REST 接口仍位于 `http://127.0.0.1:8080/api/` 下。
- MCP 客户端选择 **Streamable HTTP**，地址为 `http://127.0.0.1:8080/mcp`。将已有的 stdio 连接更新为这个地址。

## 本地测试

应用启动后，在另一个 PowerShell 窗口执行：

```powershell
.\scripts\smoke-test-mcp.ps1 -NormalizedName 猫砂
.\scripts\inspect-mcp.ps1
```

两个脚本都可用 `-McpUrl` 指定自定义端口。调试脚本使用 `npx` 临时提供 Inspector 2.16.0 和 Node.js 22.23.4。通过 Inspector 执行 `get_inventory` 时，传入 `normalizedName=猫砂`，可与同一应用的库存复购页核对。

## Agent Host

修改旧的同名条目后重新连接。以下命令用于本机部署，也适用于在 MCP 客户端所在主机建立了 SSH 端口转发的情况。

| 客户端 | 示例 |
| --- | --- |
| [Codex](https://developers.openai.com/learn/docs-mcp) | `codex mcp add family-repurchase-agent --url http://127.0.0.1:8080/mcp` |
| [Claude Code](https://code.claude.com/docs/en/mcp) | `claude mcp add --transport http family-repurchase-agent http://127.0.0.1:8080/mcp` |
| [OpenClaw](https://docs.openclaw.ai/tools/mcp) | `openclaw mcp add family-repurchase-agent --url http://127.0.0.1:8080/mcp --transport streamable-http` |

`/mcp` 只接受回环连接。云端部署时，将客户端所在主机的本地端口通过 SSH 转发到服务器的 `127.0.0.1:8080`。`import_file` 读取 Spring Boot 所在机器上的文件。默认允许工作目录下的 `examples`、`data/imports`、`imports`，也可以在启动应用前设置 `FAMILY_AGENT_IMPORT_ALLOWED_DIRS`。Windows 使用分号分隔多目录，Linux 使用冒号。

各工具的输入和返回字段见 [Tool Contract](tool_contract.md)。
