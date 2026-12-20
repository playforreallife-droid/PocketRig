# Removes the PocketRig agent: scheduled task, processes, firewall rules and the install folder.
if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit
}
$ru = (Get-UICulture).Name -match '^(ru|uk|be)'
Unregister-ScheduledTask -TaskName 'PocketRig' -Confirm:$false -ErrorAction SilentlyContinue
# only PocketRig's own processes: its agent and scripts, its PresentMon, and children of its agent (ffmpeg)
$procs = @(Get-CimInstance Win32_Process)
$agents = @($procs | Where-Object { $_.CommandLine -match 'PocketRig\\(agent\.py|sensors\.ps1|pc\.ps1|events\.ps1)' })
$agentIds = @($agents | ForEach-Object { $_.ProcessId })
$procs | Where-Object { $agentIds -contains $_.ProcessId -or $agentIds -contains $_.ParentProcessId -or $_.ExecutablePath -like '*\PocketRig\*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
# a killed PresentMon leaves its event trace session running
logman stop PocketRig -ets 2>$null | Out-Null
Get-NetFirewallRule -DisplayName 'PocketRig*' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Start-Sleep 1
Remove-Item (Join-Path ([Environment]::GetFolderPath('CommonPrograms')) 'PocketRig') -Recurse -Force -ErrorAction SilentlyContinue
$dst = Join-Path $env:ProgramFiles 'PocketRig'
Set-Location $env:TEMP
Remove-Item $dst -Recurse -Force -ErrorAction SilentlyContinue
if ($ru) {
    Write-Host 'PocketRig удалён. Драйвер PawnIO и FFmpeg (если ставились) удаляются через «Приложения» в параметрах Windows.'
    Read-Host 'Нажми Enter, чтобы закрыть'
} else {
    Write-Host 'PocketRig was removed. The PawnIO driver and FFmpeg (if installed) can be removed in Windows Settings > Apps.'
    Read-Host 'Press Enter to close'
}
