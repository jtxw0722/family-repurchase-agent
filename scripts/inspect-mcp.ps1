param(
    [string]$McpUrl = 'http://127.0.0.1:8080/mcp'
)

$ErrorActionPreference = 'Stop'

Write-Host "Connect MCP Inspector to the running Spring Boot app at $McpUrl."
& npx -y '--package=node@22.23.4' '--package=@modelcontextprotocol/inspector@2.16.0' -- mcp-inspector --web --transport http --server-url $McpUrl
exit $LASTEXITCODE
