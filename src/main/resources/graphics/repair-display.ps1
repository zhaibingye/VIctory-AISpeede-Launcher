# Windows PowerShell 5.1. User approved this operation in the GUI. Only a
# matched WUA transaction may request UAC; never run the launcher, a local
# probe, a downloaded executable or a working-directory script as admin.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$env:PSModulePath = Join-Path $PSHOME 'Modules'
Set-StrictMode -Version 2

function Get-Target([string]$hardware) {
    $all = @(Get-CimInstance Win32_PnPEntity -Filter "PNPClass='Display' AND Present=TRUE")
    $devices = @($all | Where-Object { @($_.HardwareID) -contains $hardware })
    if ($devices.Count -ne 1) { throw '无法将渲染显卡唯一对应到当前显示设备。' }
    $device = $devices[0]
    $installed = @(Get-CimInstance Win32_PnPSignedDriver -Filter "DeviceClass='DISPLAY'" | Where-Object { $_.DeviceID -eq $device.PNPDeviceID })
    if ($installed.Count -ne 1 -or -not $installed[0].DriverDate) { throw '无法确认已安装驱动。' }
    [pscustomobject]@{ All=$all; Id=$device.PNPDeviceID; Ids=@($device.HardwareID)+@($device.CompatibleID); Date=([datetime]$installed[0].DriverDate).Date; Version=$installed[0].DriverVersion }
}
function Matches-Entry($entry,$target) {
    $id=[string]$entry.DriverHardwareID
    if ($entry.DriverClass -ne 'Display' -or $id -notmatch '^PCI\\VEN_[0-9A-F]{4}&DEV_[0-9A-F]{4}(&|$)' -or $target.Ids -notcontains $id -or -not $entry.DriverVerDate -or ([datetime]$entry.DriverVerDate).Date -le $target.Date) { return $false }
    $same=@($target.All | Where-Object { (@($_.HardwareID)+@($_.CompatibleID)) -contains $id })
    return ($same.Count -eq 1 -and $same[0].PNPDeviceID -eq $target.Id)
}
function Matches-Update($u,$target) {
    if ($u.IsBeta -or $u.BundledUpdates.Count -ne 0 -or $u.InstallationBehavior.CanRequestUserInput -or -not (Matches-Entry $u $target)) { return $false }
    foreach ($entry in $u.WindowsDriverUpdateEntries) { if (-not (Matches-Entry $entry $target)) { return $false } }
    return $true
}
function Find-Driver([string]$hardware) {
    if ($hardware -notmatch '^PCI\\VEN_[0-9A-F]{4}&DEV_[0-9A-F]{4}&SUBSYS_[0-9A-F]{8}&REV_[0-9A-F]{2}$') { throw '无效的硬件 ID。' }
    $target=Get-Target $hardware
    $sm=New-Object -ComObject Microsoft.Update.ServiceManager
    $default=@($sm.Services | Where-Object { $_.IsDefaultAUService })
    $wu='9482f4b4-e343-43b6-b170-9a65bc822c77'; $mu='7971f918-a847-4430-9279-4a52d1efe18d'
    if ($default.Count -ne 1 -or $default[0].IsManaged -or @($wu,$mu) -notcontains $default[0].ServiceID) { throw '系统默认更新源不是可确认的 Microsoft 服务；受管设备请联系管理员。' }
    $session=New-Object -ComObject Microsoft.Update.Session
    $session.ClientApplicationID='VIctory Launcher - display driver'
    $search=$session.CreateUpdateSearcher(); $search.Online=$true
    if ($default[0].ServiceID -eq $wu) { $search.ServerSelection=2 } else { $search.ServerSelection=3; $search.ServiceID=$mu }
    $found=$search.Search("IsInstalled=0 AND IsHidden=0 AND Type='Driver' AND DeploymentAction='Installation'")
    if ($found.ResultCode -ne 2) { throw 'Windows Update 检索未成功。' }
    $eligible=@(foreach ($u in $found.Updates) { if (Matches-Update $u $target) { $u } })
    if ($eligible.Count -eq 0) { throw '没有比当前驱动更新且确认适用的官方显示驱动，未安装任何内容。' }
    if ($eligible.Count -ne 1) { throw '存在多个匹配项，请到 Windows Update 的可选更新中手动选择。' }
    if (-not $eligible[0].EulaAccepted) { throw '需要阅读并同意驱动许可条款，请在 Windows Update 中操作。' }
    [pscustomobject]@{ Update=$eligible[0]; Session=$session; Target=$target }
}
function Install-Matched([string]$hardware,[guid]$id,[int]$revision,[version]$baseline) {
    # Re-query in the servicing context. A caller cannot supply arbitrary
    # paths, commands, packages, or substitute a previously selected update.
    $m=Find-Driver $hardware; $u=$m.Update
    if ([guid]$u.Identity.UpdateID -ne $id -or $u.Identity.RevisionNumber -ne $revision -or [version]$m.Target.Version -ne $baseline) { throw '驱动或候选包已改变，取消安装。' }
    function Verify-Selection {
        $now=Get-Target $hardware
        if ($now.Id -ne $m.Target.Id -or [version]$now.Version -ne $baseline -or -not (Matches-Update $u $now)) { throw '设备状态已改变，取消更新。' }
    }
    $one=New-Object -ComObject Microsoft.Update.UpdateColl; $null=$one.Add($u)
    $installer=$m.Session.CreateUpdateInstaller(); $installer.Updates=$one; $installer.AllowSourcePrompts=$false; $installer.ForceQuiet=$true
    if ($installer.IsBusy -or $installer.RebootRequiredBeforeInstallation) { throw '系统已有更新任务或需要先重启。' }
    Verify-Selection
    if (-not $u.IsDownloaded) {
        $down=$m.Session.CreateUpdateDownloader(); $down.Updates=$one; $result=$down.Download()
        if ($result.ResultCode -ne 2 -or $result.GetUpdateResult(0).ResultCode -ne 2 -or -not $u.IsDownloaded) { throw '驱动下载未成功。' }
    }
    Verify-Selection
    $result=$installer.Install(); $item=$result.GetUpdateResult(0)
    if ($result.ResultCode -ne 2 -or $item.ResultCode -ne 2) { throw ('驱动安装失败，HRESULT 0x{0:X8}' -f $item.HResult) }
    if ($result.RebootRequired -or $item.RebootRequired) { return 10 }; return 0
}
try {
    $hardware=$env:VICTORY_REPAIR_PCI
    $m=Find-Driver $hardware; $id=[guid]$m.Update.Identity.UpdateID; $rev=[int]$m.Update.Identity.RevisionNumber; $baseline=[version]$m.Target.Version
    [Console]::WriteLine("匹配到：$($m.Update.Title)；设备：$hardware；当前驱动：$baseline。")
    $principal=[Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
    if ($principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { $code=Install-Matched $hardware $id $rev $baseline } else {
        # Only fixed reviewed functions and strictly typed data cross UAC. The
        # new process uses system modules and System32 as its working directory.
        $command='$ErrorActionPreference="Stop"; $env:PSModulePath=Join-Path $PSHOME "Modules"; Set-StrictMode -Version 2;' + "`n"
        foreach ($fn in @('Get-Target','Matches-Entry','Matches-Update','Find-Driver','Install-Matched')) {
            # .Definition omits an inline parameter declaration for functions
            # declared with function Name(...). Use the parsed definition instead.
            $ast=(Get-Command $fn -CommandType Function).ScriptBlock.Ast
            $command += $ast.Extent.Text + "`n"
        }
        $command += "try { exit (Install-Matched '$hardware' '$id' $rev '$baseline') } catch { Write-Error -ErrorAction Continue " + '$_.Exception.Message; exit 1 }'
        $encoded=[Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($command))
        $p=Start-Process -FilePath (Join-Path $PSHOME 'powershell.exe') -Verb RunAs -WorkingDirectory ([Environment]::SystemDirectory) -ArgumentList @('-NoLogo','-NoProfile','-NonInteractive','-EncodedCommand',$encoded) -Wait -PassThru
        $code=$p.ExitCode
    }
    if ($code -eq 10) { [Console]::WriteLine('更新已安装，请保存工作并自行重启，然后复检。') }
    elseif ($code -eq 0) { [Console]::WriteLine('Windows Update 报告驱动安装成功。') }
    else { throw '驱动更新未成功。可在 Windows Update 的更新历史记录中查看详情。' }
} catch { [Console]::WriteLine("已停止：$($_.Exception.Message)"); exit 1 }
