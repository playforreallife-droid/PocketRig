# Collects serious Windows events of the last 14 days (blue screens, sudden power-offs, hardware,
# disk and video-driver errors, crashed or hung programs) and prints them as one JSON array:
# [{t: unix seconds, sev: crit|err|warn, text: "..."}], newest first, at most 40.
# Used by agent.py (my laptop) and dot-sourced by PC Monitor Lite (son's laptop).
param([int]$Days = 14)

function Get-CriticalEvents([int]$Days = 14) {
    $start = (Get-Date).AddDays(-$Days)
    $out = New-Object System.Collections.Generic.List[object]
    $queries = @(
        @{ LogName = 'System'; StartTime = $start; ProviderName = @('Microsoft-Windows-Kernel-Power', 'BugCheck', 'Microsoft-Windows-WER-SystemErrorReporting',
            'Microsoft-Windows-WHEA-Logger', 'disk', 'Ntfs', 'Display', 'nvlddmkm', 'amdkmdag', 'Microsoft-Windows-Resource-Exhaustion-Detector') },
        @{ LogName = 'Application'; StartTime = $start; ProviderName = @('Application Error', 'Application Hang') }
    )
    foreach ($q in $queries) {
        $events = @()
        try { $events = Get-WinEvent -FilterHashtable $q -MaxEvents 400 -ErrorAction Stop } catch { }
        foreach ($e in $events) {
            $sev = $null; $text = $null; $en = $null
            $p0 = if ($e.Properties.Count -gt 0) { "$($e.Properties[0].Value)" } else { '' }
            switch ($e.ProviderName) {
                'Microsoft-Windows-Kernel-Power' {
                    if ($e.Id -eq 41) {
                        $sev = 'crit'
                        if ($p0 -and $p0 -ne '0') { $text = 'Внезапная перезагрузка после синего экрана'; $en = 'Sudden restart after a blue screen' }
                        else { $text = 'Внезапное выключение: пропало питание или ПК завис'; $en = 'Sudden power-off: power was lost or the PC froze' }
                    }
                }
                { $_ -in 'BugCheck', 'Microsoft-Windows-WER-SystemErrorReporting' } {
                    if ($e.Id -eq 1001) {
                        $code = ($p0 -split '\s')[0]
                        $sev = 'crit'; $text = "Синий экран (BSOD), код $code"; $en = "Blue screen (BSOD), code $code"
                    }
                }
                'Microsoft-Windows-WHEA-Logger' { if ($e.Level -le 2) { $sev = 'crit'; $text = 'Аппаратная ошибка (процессор, память или PCIe)'; $en = 'Hardware error (CPU, memory or PCIe)' } }
                'disk' { if ($e.Id -in 7, 11, 51) { $sev = 'crit'; $text = 'Ошибка диска: возможны битые сектора'; $en = 'Disk error: possible bad sectors' } }
                'Ntfs' { if ($e.Level -le 2 -and $e.Id -in 55, 98, 137) { $sev = 'err'; $text = 'Ошибка файловой системы на диске'; $en = 'File system error on a disk' } }
                { $_ -in 'Display', 'nvlddmkm', 'amdkmdag' } {
                    if ($e.Id -eq 4101 -or ($e.ProviderName -ne 'Display' -and $e.Level -le 2)) { $sev = 'err'; $text = 'Видеодрайвер завис и перезапустился'; $en = 'The graphics driver hung and restarted' }
                }
                'Microsoft-Windows-Resource-Exhaustion-Detector' { if ($e.Id -eq 2004) { $sev = 'warn'; $text = 'Не хватило оперативной памяти'; $en = 'Ran out of memory (RAM)' } }
                'Application Error' { if ($e.Id -eq 1000) { $sev = 'warn'; $text = "Вылетела программа: $p0"; $en = "App crashed: $p0" } }
                'Application Hang' { if ($e.Id -eq 1002) { $sev = 'warn'; $text = "Зависла и была закрыта: $p0"; $en = "App hung and was closed: $p0" } }
            }
            if ($sev) {
                $out.Add([ordered]@{ t = [int64]([DateTimeOffset]$e.TimeCreated).ToUnixTimeSeconds(); sev = $sev; text = $text; text_en = $en })
            }
        }
    }
    # newest first; collapse repeats of the same text within 10 minutes
    $sorted = $out | Sort-Object { $_.t } -Descending
    $res = New-Object System.Collections.Generic.List[object]
    foreach ($x in $sorted) {
        $dup = $res | Where-Object { $_.text -eq $x.text -and [math]::Abs($_.t - $x.t) -lt 600 } | Select-Object -First 1
        if (-not $dup) { $res.Add($x) }
        if ($res.Count -ge 40) { break }
    }
    return , $res.ToArray()
}

if ($MyInvocation.InvocationName -ne '.') {
    [Console]::OutputEncoding = [Text.Encoding]::UTF8
    [Console]::Out.WriteLine((ConvertTo-Json -InputObject (Get-CriticalEvents $Days) -Compress -Depth 3))
}
