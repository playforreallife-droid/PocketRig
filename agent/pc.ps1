# PC control helper for agent.py: reads commands from stdin, answers each with one JSON line.
#   state            -> {"vol":..,"muted":..,"mic_muted":..,"bright":..}
#   mute | mic       -> toggle speaker / microphone mute, then state
#   bright+ | bright- -> laptop screen brightness +-10, then state
#   fan | kb | hz    -> cycle Lenovo mode (Fn+Q), keyboard light off/low/high (Fn+Space), 60 Hz <-> max
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;

[Guid("5CDF2C82-841E-4546-9722-0CF74078229A"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IAudioEndpointVolume {
    int RegisterControlChangeNotify(IntPtr p);
    int UnregisterControlChangeNotify(IntPtr p);
    int GetChannelCount(out uint c);
    int SetMasterVolumeLevel(float f, ref Guid g);
    int SetMasterVolumeLevelScalar(float f, ref Guid g);
    int GetMasterVolumeLevel(out float f);
    int GetMasterVolumeLevelScalar(out float f);
    int SetChannelVolumeLevel(uint n, float f, ref Guid g);
    int SetChannelVolumeLevelScalar(uint n, float f, ref Guid g);
    int GetChannelVolumeLevel(uint n, out float f);
    int GetChannelVolumeLevelScalar(uint n, out float f);
    int SetMute([MarshalAs(UnmanagedType.Bool)] bool m, ref Guid g);
    int GetMute([MarshalAs(UnmanagedType.Bool)] out bool m);
}
[Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IMMDevice {
    int Activate(ref Guid iid, int ctx, IntPtr p, [MarshalAs(UnmanagedType.IUnknown)] out object o);
}
[Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IMMDeviceEnumerator {
    int EnumAudioEndpoints(int flow, int mask, out IntPtr devices);
    int GetDefaultAudioEndpoint(int flow, int role, out IMMDevice dev);
}
[ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")] class MMDeviceEnumeratorCo { }

public static class PcDisplay {
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct DEVMODE {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public short dmSpecVersion, dmDriverVersion, dmSize, dmDriverExtra; public int dmFields;
        public int dmPositionX, dmPositionY, dmDisplayOrientation, dmDisplayFixedOutput;
        public short dmColor, dmDuplex, dmYResolution, dmTTOption, dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public short dmLogPixels; public int dmBitsPerPel, dmPelsWidth, dmPelsHeight, dmDisplayFlags, dmDisplayFrequency,
            dmICMMethod, dmICMIntent, dmMediaType, dmDitherType, dmReserved1, dmReserved2, dmPanningWidth, dmPanningHeight;
    }
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool EnumDisplaySettings(string dev, int mode, ref DEVMODE dm);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int ChangeDisplaySettingsEx(string dev, ref DEVMODE dm, IntPtr hwnd, int flags, IntPtr param);
    static DEVMODE Current() { var d = new DEVMODE(); d.dmSize = (short)Marshal.SizeOf(d); EnumDisplaySettings(null, -1, ref d); return d; }
    public static int Hz() { return Current().dmDisplayFrequency; }
    public static int MaxHz() {
        var cur = Current(); int max = cur.dmDisplayFrequency;
        for (int i = 0; ; i++) {
            var m = new DEVMODE(); m.dmSize = (short)Marshal.SizeOf(m);
            if (!EnumDisplaySettings(null, i, ref m)) break;
            if (m.dmPelsWidth == cur.dmPelsWidth && m.dmPelsHeight == cur.dmPelsHeight && m.dmDisplayFrequency > max) max = m.dmDisplayFrequency;
        }
        return max;
    }
    /** Toggle between the panel's top rate and 60 Hz, keeping the resolution. */
    public static void Toggle() {
        var d = Current();
        int max = MaxHz();
        d.dmDisplayFrequency = d.dmDisplayFrequency >= max && max > 60 ? 60 : max;
        d.dmFields = 0x400000;   // DM_DISPLAYFREQUENCY
        ChangeDisplaySettingsEx(null, ref d, IntPtr.Zero, 1 /* CDS_UPDATEREGISTRY */, IntPtr.Zero);
    }
}

public static class PcAudio {
    static IAudioEndpointVolume Endpoint(int flow) {
        var en = (IMMDeviceEnumerator)new MMDeviceEnumeratorCo();
        IMMDevice dev;
        if (en.GetDefaultAudioEndpoint(flow, 0, out dev) != 0 || dev == null) return null;
        Guid iid = typeof(IAudioEndpointVolume).GUID;
        object o;
        dev.Activate(ref iid, 23, IntPtr.Zero, out o);
        return (IAudioEndpointVolume)o;
    }
    public static int Volume() { var e = Endpoint(0); if (e == null) return -1; float f; e.GetMasterVolumeLevelScalar(out f); return (int)Math.Round(f * 100); }
    public static int Muted(int flow) { var e = Endpoint(flow); if (e == null) return -1; bool m; e.GetMute(out m); return m ? 1 : 0; }
    public static void ToggleMute(int flow) { var e = Endpoint(flow); if (e == null) return; bool m; e.GetMute(out m); Guid g = Guid.Empty; e.SetMute(!m, ref g); }
}
'@

function Get-Bright {
    try { [int](Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightness -ErrorAction Stop | Select-Object -First 1).CurrentBrightness } catch { -1 }
}
function Set-Bright([int]$delta) {
    try {
        $cur = Get-Bright
        if ($cur -lt 0) { return }
        $new = [math]::Max(0, [math]::Min(100, $cur + $delta))
        Get-CimInstance -Namespace root/wmi -ClassName WmiMonitorBrightnessMethods | Select-Object -First 1 |
            Invoke-CimMethod -MethodName WmiSetBrightness -Arguments @{ Timeout = [uint32]1; Brightness = [byte]$new } | Out-Null
    } catch { }
}

function Invoke-Lenovo([string]$cls, [string]$method, [hashtable]$args2) {
    $o = Get-CimInstance -Namespace root/WMI -ClassName $cls -ErrorAction Stop | Select-Object -First 1
    if ($args2) { Invoke-CimMethod -InputObject $o -MethodName $method -Arguments $args2 -ErrorAction Stop }
    else { Invoke-CimMethod -InputObject $o -MethodName $method -ErrorAction Stop }
}
function Get-Lenovo {
    $st = @{ fan = -1; kb = -1; fan1 = -1; fan2 = -1 }
    try { $st.fan = [int](Invoke-Lenovo LENOVO_GAMEZONE_DATA GetSmartFanMode).Data } catch { }
    try { $st.kb = [int](Invoke-Lenovo LENOVO_LIGHTING_METHOD Get_Lighting_Current_Status @{ Lighting_ID = [byte]0 }).Current_Brightness_Level } catch { }
    try { $st.fan1 = [int](Invoke-Lenovo LENOVO_FAN_METHOD Fan_GetCurrentFanSpeed @{ FanID = [byte]0 }).CurrentFanSpeed } catch { }   # rpm
    try { $st.fan2 = [int](Invoke-Lenovo LENOVO_FAN_METHOD Fan_GetCurrentFanSpeed @{ FanID = [byte]1 }).CurrentFanSpeed } catch { }
    $st
}
function Set-Fan([int]$mode) {          # 1 quiet, 2 balanced, 3 performance (same as Fn+Q)
    if ($mode -ge 1 -and $mode -le 3) { Invoke-Lenovo LENOVO_GAMEZONE_DATA SetSmartFanMode @{ Data = [uint32]$mode } | Out-Null }
}
function Set-Light([int]$id, [int]$level, [int]$state) {
    Invoke-Lenovo LENOVO_LIGHTING_METHOD Set_Lighting_Current_Status @{ Lighting_ID = [byte]$id; Current_Brightness_Level = [byte]$level; Current_State_Type = [byte]$state } | Out-Null
}

$bright = Get-Bright
$len = Get-Lenovo

$brightAt = [DateTime]::Now
while ($true) {
    $cmd = [Console]::In.ReadLine()
    if ($null -eq $cmd) { break }
    try {
        switch ($cmd.Trim()) {
            'mute'    { [PcAudio]::ToggleMute(0) }
            'mic'     { [PcAudio]::ToggleMute(1) }
            'bright+' { Set-Bright 10; $brightAt = [DateTime]::MinValue }
            'bright-' { Set-Bright -10; $brightAt = [DateTime]::MinValue }
            'fan'     { $m = $len.fan + 1; if ($m -lt 1 -or $m -gt 3) { $m = 1 }; Set-Fan $m; $brightAt = [DateTime]::MinValue }
            'kb'      { $l = switch ($len.kb) { 2 { 3 } 3 { 1 } default { 2 } }; Set-Light 0 $l 1; $brightAt = [DateTime]::MinValue }   # 1 off, 2 low, 3 high (0 is ignored)
            'hz'      { [PcDisplay]::Toggle() }
        }
        if (([DateTime]::Now - $brightAt).TotalSeconds -gt 5) { $bright = Get-Bright; $len = Get-Lenovo; $brightAt = [DateTime]::Now }   # WMI is slow
        $state = [ordered]@{ vol = [PcAudio]::Volume(); muted = [PcAudio]::Muted(0); mic_muted = [PcAudio]::Muted(1); bright = $bright; fan = $len.fan; kb = $len.kb; fan1 = $len.fan1; fan2 = $len.fan2; hz = [PcDisplay]::Hz(); hz_max = [PcDisplay]::MaxHz() }
        [Console]::Out.WriteLine((ConvertTo-Json $state -Compress))
    } catch {
        [Console]::Out.WriteLine('{"error":"' + ($_.Exception.Message -replace '["\\\r\n]', ' ') + '"}')
    }
    [Console]::Out.Flush()
}
