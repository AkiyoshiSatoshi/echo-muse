param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$SdkToken,

    [switch]$OpenPairing
)

$ErrorActionPreference = 'Stop'
$trimmed = $SdkToken.Trim()
if ($trimmed -notmatch '^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$') {
    throw "SDKトークンの形式が不正です。gadgets.muse.ai で発行された 48文字の mgst_... トークンを指定してください。"
}

$adbCmd = Get-Command adb -ErrorAction SilentlyContinue
$adb = if ($adbCmd) { $adbCmd.Source } else { "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" }
if (-not (Test-Path $adb)) {
    throw "adb.exe が見つかりません。Android SDK platform-tools を確認してください。"
}

Write-Host "Echo Show 5 の Echo Muse へ SDKトークンを送信しています..."
$out = (& $adb shell "am broadcast -a jp.nuits.echomuse.ACTION_SET_TOKEN -n jp.nuits.echomuse/.service.AdminCommandReceiver --es token '$trimmed'") -join "`n"
Write-Host $out
if ($out -notmatch 'result=0') {
    throw "SDKトークンの設定に失敗しました: $out"
}

if ($OpenPairing) {
    Write-Host "BLEペアリング受付（10分間）を開始しています..."
    $pout = (& $adb shell "am broadcast -a jp.nuits.echomuse.ACTION_START_PAIRING -n jp.nuits.echomuse/.service.AdminCommandReceiver") -join "`n"
    Write-Host $pout
}
