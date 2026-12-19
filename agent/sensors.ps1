# Reads hardware sensors through LibreHardwareMonitorLib and prints one JSON line per second.
# Started by agent.py; needs administrator rights (and the PawnIO driver) for CPU temperature.
$ErrorActionPreference = 'Stop'
$lib = Join-Path $PSScriptRoot 'vendor\lhm\LibreHardwareMonitorLib.dll'
[void][Reflection.Assembly]::LoadFrom($lib)   # LoadFrom resolves the library's dependencies from its own folder

$c = New-Object LibreHardwareMonitor.Hardware.Computer
$c.IsCpuEnabled = $true
$c.IsGpuEnabled = $true
$c.IsMemoryEnabled = $true
$c.IsNetworkEnabled = $true
$c.IsBatteryEnabled = $true
$c.Open()

function Add-Sensors($hw, $list) {
    $hw.Update()
    foreach ($s in $hw.Sensors) {
        if ($null -ne $s.Value) {
            $list.Add([ordered]@{ hw = $hw.Name; t = "$($hw.HardwareType)"; k = "$($s.SensorType)"; n = $s.Name; v = [math]::Round([double]$s.Value, 2) })
        }
    }
    foreach ($sub in $hw.SubHardware) { Add-Sensors $sub $list }
}

while ($true) {
    $list = New-Object System.Collections.Generic.List[object]
    foreach ($hw in $c.Hardware) {
        try { Add-Sensors $hw $list } catch { }
    }
    [Console]::Out.WriteLine((ConvertTo-Json -InputObject $list.ToArray() -Compress -Depth 3))
    [Console]::Out.Flush()
    Start-Sleep -Milliseconds 1000
}
