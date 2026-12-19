# Shows a one-time code to pair a phone with this PC over Wi-Fi (valid 10 minutes).
$ru = (Get-UICulture).Name -match '^(ru|uk|be)'
try { $p = Invoke-RestMethod 'http://127.0.0.1:28260/pair/new' -TimeoutSec 5 }
catch {
    if ($ru) { Write-Host 'Агент PocketRig не отвечает. Он запущен?' -ForegroundColor Red } else { Write-Host 'The PocketRig agent does not answer. Is it running?' -ForegroundColor Red }
    return
}
$code = $p.code.Substring(0, 3) + ' ' + $p.code.Substring(3)
Write-Host ''
if ($ru) {
    Write-Host 'Подключение телефона по Wi-Fi:' -ForegroundColor Cyan
    Write-Host '  1. Телефон и этот ПК должны быть в одной сети Wi-Fi.'
    Write-Host "  2. Открой PocketRig на телефоне, выбери «$($p.host)» и введи код:"
} else {
    Write-Host 'Pair your phone over Wi-Fi:' -ForegroundColor Cyan
    Write-Host '  1. The phone and this PC must be on the same Wi-Fi network.'
    Write-Host "  2. Open PocketRig on the phone, pick `"$($p.host)`" and enter the code:"
}
Write-Host ''
Write-Host "        $code" -ForegroundColor Green
Write-Host ''
if ($ru) { Write-Host "  Код действует 10 минут. Адрес ПК: $($p.ips -join ', ')" -ForegroundColor DarkGray }
else { Write-Host "  The code is valid for 10 minutes. PC address: $($p.ips -join ', ')" -ForegroundColor DarkGray }
