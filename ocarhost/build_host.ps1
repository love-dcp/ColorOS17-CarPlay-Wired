param(
    [string]$Sdk = "$env:LOCALAPPDATA\Android\Sdk"
)
$ErrorActionPreference = 'Stop'
$bt = Join-Path $Sdk 'build-tools\37.0.0'
$androidJar = Join-Path $Sdk 'platforms\android-36\android.jar'
$javac = 'C:\Program Files\Java\jdk-25.0.3\bin\javac.exe'
$jar = 'C:\Program Files\Java\jdk-25.0.3\bin\jar.exe'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root
Remove-Item classes,dexout,ui.jar,api-unsigned.apk,api-withdex.apk,api-aligned.apk,ocarhost.apk,ocarhost.jar,ocarhost.dex -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory classes,dexout | Out-Null
& (Join-Path $bt 'aapt2.exe') link -o api-unsigned.apk -I $androidJar --manifest AndroidManifest.xml --min-sdk-version 29 --target-sdk-version 35
$files = @(
    'src\com\n\ocarhost\HostActivity.java',
    'src\com\n\ocarhost\SurfaceProvider.java',
    'src\com\n\ocarhost\RootBridge.java',
    'src\com\n\ocarhost\OcarCastHost.java',
    'src\com\n\ocarhost\CarWithBridgeHost.java',
    'src\com\n\ocarhost\TouchInjectHost.java',
'src\com\n\ocarhost\WakeLockHost.java',
    'src\com\n\ocarhost\AudioCaptureHost.java',
    'src\com\n\ocarhost\OverlayService.java',
    'src\com\n\ocarhost\OverlayActivity.java',
    'src\com\n\ocarhost\CarUiActivity.java',
    'src\com\n\ocarhost\CarUiRenderer.java',
    'src\com\n\ocarhost\LiquidIcons.java',
    'src\com\n\ocarhost\GlassOverlayButton.java',
    'src\com\n\ocarhost\carui\SpringPhysics.java',
    'src\com\n\ocarhost\carui\CarPlayTheme.java',
    'src\com\n\ocarhost\carui\CarPlayIcons.java',
    'src\com\n\ocarhost\carui\CarPlayCustomApps.java',
    'src\com\n\ocarhost\carui\CarPlaySystemState.java',
    'src\com\n\ocarhost\carui\CarPlayMediaBrowser.java',
    'src\com\n\ocarhost\carui\CarPlayNotificationListener.java',
    'src\com\n\ocarhost\carui\CarPlayTtsAnnouncer.java',
    'src\com\n\ocarhost\carui\CarPlayPhoneManager.java',
    'src\com\n\ocarhost\carui\CarPlayDesktopView.java',
    'src\com\oplus\ocar\connect\sdk\ocarmanager\CodecSurface.java',
    'src\com\oplus\ocar\connect\sdk\ocarmanager\DisplayCodecSize.java'
)
$ErrorActionPreference = 'Continue'
$javacOut = & $javac -source 11 -target 11 -Xlint:none -nowarn -classpath $androidJar -d classes $files 2>&1
$javacRc = $LASTEXITCODE
if ($javacOut) { $javacOut | Out-File (Join-Path $root 'javac.log') -Encoding utf8 }
$ErrorActionPreference = 'Stop'
if ($javacRc -ne 0) {
    if ($javacOut) { $javacOut | Select-Object -Last 60 }
    throw "javac failed rc=$javacRc"
}
& $jar cf ui.jar -C classes .
& (Join-Path $bt 'd8.bat') --lib $androidJar --min-api 29 --output dexout ui.jar
Copy-Item api-unsigned.apk api-withdex.apk -Force
Copy-Item dexout\classes.dex ocarhost.dex -Force
python -c "import zipfile; z=zipfile.ZipFile('api-withdex.apk','a',zipfile.ZIP_DEFLATED); z.write('dexout/classes.dex','classes.dex'); z.close()"
& (Join-Path $bt 'zipalign.exe') -f 4 api-withdex.apk api-aligned.apk | Out-Null
$ErrorActionPreference = 'Continue'
& (Join-Path $bt 'apksigner.bat') sign --ks "$env:USERPROFILE\.android\debug.keystore" --ks-pass pass:android --key-pass pass:android --out ocarhost.apk api-aligned.apk 2>&1 | Out-Null
$ErrorActionPreference = 'Stop'
Get-Item ocarhost.apk, ocarhost.dex | Select-Object Name,Length
