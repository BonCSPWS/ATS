#requires -Version 7.0
param(
    [string] $Bind = '127.0.0.1',
    [ValidateRange(1, 65535)]
    [int] $Port = 8765,
    [string] $Certificate = (Join-Path $PSScriptRoot 'data/office-cert.pem'),
    [string] $PrivateKey = (Join-Path $PSScriptRoot 'data/office.key')
)

$ErrorActionPreference = 'Stop'
$office = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'office.py')).ProviderPath
$scratch = Join-Path (Split-Path -Parent $PSScriptRoot) 'временное'
$null = New-Item -ItemType Directory -Force -Path $scratch
$env:TEMP = $scratch
$env:TMP = $scratch
$python = & py -3.12 -B -c 'import sys; print(sys.executable)'
if ($LASTEXITCODE -ne 0 -or !$python) { throw 'Для автозапуска нужен Python 3.12.' }
$pythonw = (Resolve-Path -LiteralPath (Join-Path (Split-Path -Parent $python) 'pythonw.exe')).ProviderPath

$defaultCert = Join-Path $PSScriptRoot 'data/office-cert.pem'
$defaultKey = Join-Path $PSScriptRoot 'data/office.key'
if ($Bind -eq '127.0.0.1' -and $Certificate -eq $defaultCert -and $PrivateKey -eq $defaultKey -and
    !(Test-Path -LiteralPath $Certificate) -and !(Test-Path -LiteralPath $PrivateKey)) {
    & (Join-Path $PSScriptRoot 'New-LocalCertificate.ps1')
}
$Certificate = (Resolve-Path -LiteralPath $Certificate).ProviderPath
$PrivateKey = (Resolve-Path -LiteralPath $PrivateKey).ProviderPath
$log = Join-Path $scratch 'office-autostart.log'
$bindAddress = [ipaddress]::Parse($Bind)
if ($bindAddress.AddressFamily -ne [System.Net.Sockets.AddressFamily]::InterNetwork) {
    throw 'Укажите IPv4-адрес, на котором должна слушать служба.'
}

$taskName = 'CDR Office'
$task = Get-ScheduledTask -TaskName $taskName -TaskPath '\' -ErrorAction SilentlyContinue
if ($task) {
    if ($task.Actions.Count -ne 1 -or $task.Actions[0].Arguments -notlike "*`"$office`"*") {
        throw 'Задача CDR Office уже принадлежит другой установке.'
    }
    if ($task.State -eq 'Running') {
        Stop-ScheduledTask -TaskName $taskName -TaskPath '\'
    }
}

$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$arguments = "-B -X utf8 `"$office`" serve --bind $bindAddress --port $Port --cert `"$Certificate`" --key `"$PrivateKey`" --log `"$log`""
$action = New-ScheduledTaskAction -Execute $pythonw -Argument $arguments -WorkingDirectory $scratch
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $identity.Name
$principal = New-ScheduledTaskPrincipal -UserId $identity.User.Value -LogonType Interactive -RunLevel Limited
$settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)

$null = Register-ScheduledTask -TaskName $taskName -TaskPath '\' -Action $action -Trigger $trigger `
    -Principal $principal -Settings $settings -Description 'Локальная служба торговой конторы АТС' -Force
Start-ScheduledTask -TaskName $taskName -TaskPath '\'
Write-Output "Автозапуск АТС настроен. Журнал: $log"
