param(
    [string]$McpUrl = 'http://127.0.0.1:8080/mcp',
    [string]$NormalizedName = '',
    [int]$TimeoutSeconds = 15
)

$ErrorActionPreference = 'Stop'
$headers = @{ Accept = 'application/json, text/event-stream' }

function Invoke-McpMessage($Message) {
    $options = @{
        Uri = $McpUrl
        Method = 'Post'
        Headers = $headers
        ContentType = 'application/json; charset=utf-8'
        Body = [Text.Encoding]::UTF8.GetBytes(($Message | ConvertTo-Json -Depth 12 -Compress))
        TimeoutSec = $TimeoutSeconds
        UseBasicParsing = $true
    }
    Invoke-WebRequest @options
}

function Get-McpResult($Response, [int]$Id) {
    # Windows PowerShell can use a different default encoding for SSE without a charset.
    $content = [Text.Encoding]::UTF8.GetString($Response.RawContentStream.ToArray())
    if ([string]$Response.Headers['Content-Type'] -like 'text/event-stream*') {
        $messages = foreach ($event in ($content -split '\r?\n\r?\n')) {
            $payload = ($event -split '\r?\n' | Where-Object { $_ -like 'data:*' } |
                ForEach-Object { $_.Substring(5).TrimStart() }) -join [Environment]::NewLine
            if ($payload) { $payload | ConvertFrom-Json }
        }
    } else {
        $messages = $content | ConvertFrom-Json
    }

    $message = $messages | Where-Object { $_.id -eq $Id } | Select-Object -First 1
    if ($message.error) { throw "MCP request $Id failed: $($message.error.message)" }
    if ($null -eq $message.result) { throw "No MCP result for request $Id." }
    $message.result
}

$initialize = Invoke-McpMessage @{
    jsonrpc = '2.0'
    id = 1
    method = 'initialize'
    params = @{
        protocolVersion = '2025-06-18'
        capabilities = @{}
        clientInfo = @{ name = 'family-agent-smoke-test'; version = '1.0.0' }
    }
}
$session = @($initialize.Headers['Mcp-Session-Id'])[0]
if ($session) { $headers['Mcp-Session-Id'] = $session }

try {
    $serverInfo = Get-McpResult $initialize 1
    $headers['MCP-Protocol-Version'] = $serverInfo.protocolVersion
    Invoke-McpMessage @{ jsonrpc = '2.0'; method = 'notifications/initialized' } | Out-Null

    $toolList = Get-McpResult (Invoke-McpMessage @{ jsonrpc = '2.0'; id = 2; method = 'tools/list' }) 2
    $expected = @('import_file', 'record_purchase', 'compare_price', 'search_purchase_records', 'get_inventory', 'generate_report')
    $toolNames = @($toolList.tools | ForEach-Object { $_.name })
    if ($toolNames.Count -ne $expected.Count -or (Compare-Object $expected $toolNames)) {
        throw "Unexpected tool list: $($toolNames -join ', ')"
    }

    if ($NormalizedName) {
        $inventory = Get-McpResult (Invoke-McpMessage @{
            jsonrpc = '2.0'
            id = 3
            method = 'tools/call'
            params = @{ name = 'get_inventory'; arguments = @{ normalizedName = $NormalizedName } }
        }) 3
        if ($inventory.isError) { throw "get_inventory failed: $($inventory.content[0].text)" }
        $summary = $inventory.structuredContent
        if ($summary.normalizedName -ne $NormalizedName) {
            throw 'get_inventory did not return the requested product.'
        }
        foreach ($field in @('tracked', 'estimatedQuantity', 'unit', 'remainingDays', 'depletionDate', 'reminderDate')) {
            if ($null -eq $summary.PSObject.Properties[$field]) {
                throw "get_inventory omitted the $field field."
            }
        }
        $summary | ConvertTo-Json -Depth 10
    }

    Write-Host "MCP smoke test passed. Tools: $($toolNames -join ', ')"
} finally {
    if ($session) {
        Invoke-WebRequest -Uri $McpUrl -Method Delete -Headers $headers -TimeoutSec $TimeoutSeconds -UseBasicParsing | Out-Null
    }
}
