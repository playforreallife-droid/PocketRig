# Programs for the launch buttons. Without -Target: lists the Start menu and desktop shortcuts as JSON and saves an icon for each.
# With -Target: saves the icon of that one file or app. Icons are named by the MD5 of the target; existing ones are kept.
param([Parameter(Mandatory)][string]$Icons, [string]$Target)
$ErrorActionPreference = 'SilentlyContinue'
[Console]::OutputEncoding = New-Object Text.UTF8Encoding $false
[Diagnostics.Process]::GetCurrentProcess().PriorityClass = 'BelowNormal'
Add-Type -AssemblyName PresentationCore, WindowsBase
Add-Type -ReferencedAssemblies PresentationCore, WindowsBase, System.Xaml -TypeDefinition @'
using System; using System.IO; using System.Runtime.InteropServices; using System.Windows; using System.Windows.Interop; using System.Windows.Media; using System.Windows.Media.Imaging;
public static class ShellIcon {
    [ComImport, Guid("bcc18b79-ba16-442f-80c4-8a59c30c463b"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IShellItemImageFactory { [PreserveSig] int GetImage(SIZE size, int flags, out IntPtr bitmap); }
    [StructLayout(LayoutKind.Sequential)] struct SIZE { public int cx, cy; }
    [DllImport("shell32.dll", CharSet = CharSet.Unicode, PreserveSig = false)]
    static extern void SHCreateItemFromParsingName(string path, IntPtr ctx, [MarshalAs(UnmanagedType.LPStruct)] Guid iid, [MarshalAs(UnmanagedType.Interface)] out IShellItemImageFactory item);
    [DllImport("gdi32.dll")] static extern bool DeleteObject(IntPtr h);

    public static bool Save(string name, string file, int size) {
        IntPtr h = IntPtr.Zero;
        try {
            IShellItemImageFactory f;
            SHCreateItemFromParsingName(name, IntPtr.Zero, typeof(IShellItemImageFactory).GUID, out f);
            if (f.GetImage(new SIZE { cx = size, cy = size }, 4, out h) != 0) return false;       // 4 = icon, never a thumbnail
            BitmapSource s = Imaging.CreateBitmapSourceFromHBitmap(h, IntPtr.Zero, Int32Rect.Empty, BitmapSizeOptions.FromEmptyOptions());
            int w = s.PixelWidth, n = s.PixelHeight; byte[] px = new byte[w * n * 4];
            s.CopyPixels(px, w * 4, 0);
            bool alpha = false; for (int i = 3; i < px.Length; i += 4) if (px[i] != 0) { alpha = true; break; }
            // a program with only a small icon gets it framed in the middle of an empty square: take the small one itself
            if (size > 48) {
                int far = 0;
                for (int y = 8; y < n - 8; y++) for (int x = 8; x < w - 8; x++) if (px[(y * w + x) * 4 + 3] > 8)
                    far = Math.Max(far, Math.Max(Math.Abs(2 * x - w), Math.Abs(2 * y - n)));
                if (alpha && far < size / 2) return Save(name, file, 48);
            }
            // the shell hands out premultiplied colours
            BitmapSource t = BitmapSource.Create(w, n, 96, 96, alpha ? PixelFormats.Pbgra32 : PixelFormats.Bgr32, null, px, w * 4);
            PngBitmapEncoder e = new PngBitmapEncoder(); e.Frames.Add(BitmapFrame.Create(t));
            using (FileStream o = File.Create(file + ".tmp")) e.Save(o);
            File.Delete(file); File.Move(file + ".tmp", file);
            return true;
        } catch { return false; } finally { if (h != IntPtr.Zero) DeleteObject(h); }
    }
}
'@
$md5 = [Security.Cryptography.MD5]::Create()
function Save-Icon($t) {
    $id = -join ($md5.ComputeHash([Text.Encoding]::UTF8.GetBytes($t)) | ForEach-Object { $_.ToString('x2') })
    $file = Join-Path $Icons "$id.png"
    $name = if ($t.StartsWith('app:')) { 'shell:AppsFolder\' + $t.Substring(4) } else { $t.Substring(5) }
    if ((Test-Path -LiteralPath $file) -or [ShellIcon]::Save($name, $file, 256)) { $id } else { '' }
}
if ($Target) { Save-Icon $Target; exit }

$list = New-Object Collections.ArrayList
$seen = @{}
foreach ($d in [Environment]::GetFolderPath('Desktop'), [Environment]::GetFolderPath('CommonDesktopDirectory')) {
    foreach ($f in Get-ChildItem -LiteralPath $d -File | Where-Object { $_.Extension -in '.lnk', '.url' }) {
        if (-not $seen[$f.BaseName]) { $seen[$f.BaseName] = 1; [void]$list.Add(@{ name = $f.BaseName; target = 'file:' + $f.FullName; desktop = $true }) }
    }
}
foreach ($a in Get-StartApps) {
    if ($seen[$a.Name] -or $a.AppID -match '^https?://' -or $a.Name -match 'uninstall|readme|удалить|удаление|деинсталл') { continue }
    $seen[$a.Name] = 1
    [void]$list.Add(@{ name = $a.Name; target = $(if ($a.AppID -match '^[a-z][a-z0-9+.-]+://') { 'url:' } else { 'app:' }) + $a.AppID; desktop = $false })
}
foreach ($x in $list) { $x.icon = if ($x.target.StartsWith('url:')) { '' } else { Save-Icon $x.target } }
ConvertTo-Json -Compress -InputObject @($list)
