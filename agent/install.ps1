# PocketRig agent installer / updater. Run "Install PocketRig.cmd" (it asks for administrator rights itself).
#
# What it does, in order:
#   1. finds Python 3.10+ (offers to install it with winget if missing)
#   2. copies the agent to %ProgramFiles%\PocketRig
#   3. downloads the parts it needs from their official sources:
#        LibreHardwareMonitor (sensors)   github.com/LibreHardwareMonitor/LibreHardwareMonitor
#        PresentMon (FPS)                 github.com/GameTechDev/PresentMon
#        Android platform-tools (adb)     dl.google.com   - only for the USB cable link
#        FFmpeg (screen video, optional)  winget Gyan.FFmpeg
#   4. lets LibreHardwareMonitor install the PawnIO driver (needed for CPU temperature)
#   5. registers the "PocketRig" scheduled task: starts the agent at logon, with administrator rights
param([switch]$NoDownload)   # reuse what is already in the install folder (updates, offline machines)

if (-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    $a = "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`"" + $(if ($NoDownload) { ' -NoDownload' } else { '' })
    Start-Process powershell -Verb RunAs -ArgumentList $a
    exit
}
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'          # Invoke-WebRequest is very slow with the progress bar
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$ru = (Get-UICulture).Name -match '^(ru|uk|be)'
function T([string]$r, [string]$e) { if ($ru) { $r } else { $e } }
function Say([string]$r, [string]$e, [string]$color = 'Gray') { Write-Host (T $r $e) -ForegroundColor $color }
function Ask([string]$r, [string]$e) { (Read-Host ((T $r $e) + ' [Y/n]')) -notmatch '^(n|н)' }
trap { Say "ОШИБКА: $_" "ERROR: $_" Red; Read-Host (T 'Нажми Enter, чтобы закрыть' 'Press Enter to close'); exit 1 }

$src = $PSScriptRoot
$dst = Join-Path $env:ProgramFiles 'PocketRig'
$vendor = Join-Path $dst 'vendor'
Say '== Установка агента PocketRig ==' '== Installing the PocketRig agent ==' Cyan

# 1. Python
function Find-Pythonw {
    foreach ($cmd in 'py', 'python') {
        try {
            $exe = & $cmd -c "import sys; print(sys.executable if sys.version_info >= (3, 10) else '')" 2>$null
            if ($exe) { $w = Join-Path (Split-Path $exe) 'pythonw.exe'; if (Test-Path $w) { return $w } }
        } catch { }
    }
    $null
}
$pythonw = Find-Pythonw
if (-not $pythonw) {
    Say 'Python 3.10+ не найден.' 'Python 3.10+ was not found.' Yellow
    if (-not (Ask 'Установить Python через winget?' 'Install Python with winget?')) { throw (T 'нужен Python 3.10+' 'Python 3.10+ is required') }
    winget install --id Python.Python.3.13 -e --scope machine --accept-package-agreements --accept-source-agreements
    $env:PATH = [Environment]::GetEnvironmentVariable('PATH', 'Machine') + ';' + [Environment]::GetEnvironmentVariable('PATH', 'User')
    $pythonw = Find-Pythonw
    if (-not $pythonw) { throw (T 'Python установлен, но не найден. Запусти установщик ещё раз.' 'Python was installed but not found. Run the installer again.') }
}
Say "Python: $pythonw" "Python: $pythonw"

# 2. stop a running agent, copy the files
Unregister-ScheduledTask -TaskName 'PocketRig' -Confirm:$false -ErrorAction SilentlyContinue
# only PocketRig's own processes: its agent and scripts, its PresentMon, and children of its agent (ffmpeg)
$procs = @(Get-CimInstance Win32_Process)
$agents = @($procs | Where-Object { $_.CommandLine -match 'PocketRig\\(agent\.py|sensors\.ps1|pc\.ps1|events\.ps1)' })
$agentIds = @($agents | ForEach-Object { $_.ProcessId })
$procs | Where-Object { $agentIds -contains $_.ProcessId -or $agentIds -contains $_.ParentProcessId -or $_.ExecutablePath -like '*\PocketRig\*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
# a killed PresentMon leaves its event trace session running
logman stop PocketRig -ets 2>$null | Out-Null
New-Item -ItemType Directory -Force $dst, $vendor | Out-Null
foreach ($f in 'agent.py', 'panel.py', 'panel.html', 'panel.ico', 'panel_off.ico', 'buttons.py', 'clips.py', 'busy.py', 'lang.py', 'apps.ps1', 'pc.ps1', 'sensors.ps1', 'events.ps1', 'pair.ps1', 'uninstall.ps1', 'Uninstall PocketRig.cmd', 'Pair phone.cmd') {
    Copy-Item (Join-Path $src $f) $dst -Force
}
Get-ChildItem $dst -File | Unblock-File

# 3. downloads
function Get-GitHubAsset([string]$repo, [string]$pattern, [string]$out) {
    $rel = Invoke-RestMethod "https://api.github.com/repos/$repo/releases/latest" -Headers @{ 'User-Agent' = 'PocketRig-installer' }
    $asset = $rel.assets | Where-Object { $_.name -match $pattern } | Select-Object -First 1
    if (-not $asset) { throw "$repo $($rel.tag_name): no asset matching $pattern" }
    Write-Host "  $($asset.name) ($([math]::Round($asset.size / 1MB, 1)) MB)"
    Invoke-WebRequest $asset.browser_download_url -OutFile $out -UseBasicParsing
}
if (-not $NoDownload) {
    Say 'Скачиваю компоненты…' 'Downloading components…' Cyan
    $tmp = Join-Path $env:TEMP 'pocketrig-setup'
    New-Item -ItemType Directory -Force $tmp | Out-Null

    Get-GitHubAsset 'LibreHardwareMonitor/LibreHardwareMonitor' '^LibreHardwareMonitor\.zip$' "$tmp\lhm.zip"
    if (Test-Path "$vendor\lhm") { Remove-Item "$vendor\lhm" -Recurse -Force }
    Expand-Archive "$tmp\lhm.zip" "$vendor\lhm" -Force

    New-Item -ItemType Directory -Force "$vendor\presentmon" | Out-Null
    Get-GitHubAsset 'GameTechDev/PresentMon' '^PresentMon-[\d.]+-x64\.exe$' "$vendor\presentmon\PresentMon.exe"

    if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
        Write-Host '  platform-tools (adb)'
        Invoke-WebRequest 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile "$tmp\pt.zip" -UseBasicParsing
        if (Test-Path "$vendor\platform-tools") { Remove-Item "$vendor\platform-tools" -Recurse -Force }
        Expand-Archive "$tmp\pt.zip" $vendor -Force
    }
    Remove-Item $tmp -Recurse -Force -ErrorAction SilentlyContinue

    if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue) -and
        -not (Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages" -Filter '*FFmpeg*' -ErrorAction SilentlyContinue)) {
        if (Ask 'Установить FFmpeg (нужен для трансляции экрана на телефон)?' 'Install FFmpeg (needed to show the PC screen on the phone)?') {
            winget install --id Gyan.FFmpeg -e --accept-package-agreements --accept-source-agreements
        }
    }
    Get-ChildItem $vendor -Recurse -File | Unblock-File
}
if (-not (Test-Path "$vendor\lhm\LibreHardwareMonitorLib.dll")) { throw (T 'нет LibreHardwareMonitor в папке vendor' 'LibreHardwareMonitor is missing from the vendor folder') }

# 4. PawnIO driver for CPU temperature: LibreHardwareMonitor offers to install it on its first start
$pawn = Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\PawnIO' -ErrorAction SilentlyContinue
if (-not $pawn) {
    Say 'Сейчас откроется LibreHardwareMonitor: согласись установить драйвер PawnIO, затем закрой окно программы.' `
        'LibreHardwareMonitor will open now: accept the PawnIO driver, then close its window.' Yellow
    Start-Process "$vendor\lhm\LibreHardwareMonitor.exe" -Wait
}

# 5. scheduled task: at logon of this user, highest privileges, no time limit, also on battery
$user = "$env:USERDOMAIN\$env:USERNAME"
$action = New-ScheduledTaskAction -Execute $pythonw -Argument "`"$dst\agent.py`"" -WorkingDirectory $dst
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
$principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Highest
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit 0 `
    -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName 'PocketRig' -Action $action -Trigger $trigger -Principal $principal -Settings $settings -Force | Out-Null
Start-ScheduledTask -TaskName 'PocketRig'

# Start menu: pairing a phone later, and removal
$menu = Join-Path ([Environment]::GetFolderPath('CommonPrograms')) 'PocketRig'
New-Item -ItemType Directory -Force $menu | Out-Null
$sh = New-Object -ComObject WScript.Shell
foreach ($l in @(@((T 'Подключить телефон' 'Pair a phone'), 'Pair phone.cmd'), @((T 'Удалить PocketRig' 'Uninstall PocketRig'), 'Uninstall PocketRig.cmd'))) {
    $lnk = $sh.CreateShortcut((Join-Path $menu ($l[0] + '.lnk')))
    $lnk.TargetPath = Join-Path $dst $l[1]
    $lnk.WorkingDirectory = $dst
    $lnk.Save()
}

Say 'Жду ответа агента…' 'Waiting for the agent…'
$s = $null
for ($i = 0; $i -lt 20 -and -not $s; $i++) {
    Start-Sleep 1
    try { $s = Invoke-RestMethod 'http://127.0.0.1:28260/stats' -TimeoutSec 2 } catch { }
}
if ($s) {
    Say 'Готово! Агент работает.' 'Done! The agent is running.' Green
    # the control window: the agent has made its shortcut by now
    $window = Join-Path $dst 'PocketRig.lnk'
    if (Test-Path $window) {
        Copy-Item $window $menu -Force
        Say 'Открываю окно PocketRig. Потом его можно открыть из меню «Пуск» или значком возле часов.' `
            'Opening the PocketRig window. Later, open it from the Start menu or from the icon next to the clock.'
        Start-Process explorer.exe "`"$window`""
    }
    & (Join-Path $dst 'pair.ps1')
} else {
    Say "Задача создана, но агент не ответил. Журнал: $dst\agent.log" "The task was created but the agent did not answer. Log: $dst\agent.log" Red
}
Read-Host (T 'Нажми Enter, чтобы закрыть' 'Press Enter to close')
