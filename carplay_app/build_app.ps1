param(
    [string]$Sdk = "$env:LOCALAPPDATA\Android\Sdk"
)
$ErrorActionPreference = 'Stop'
$app = Split-Path -Parent $MyInvocation.MyCommand.Path
$carplay = Split-Path -Parent $app
$ocar = Join-Path $carplay 'ocarhost'
$bt = Join-Path $Sdk 'build-tools\37.0.0'
$androidJar = Join-Path $Sdk 'platforms\android-36\android.jar'
$javac = 'C:\Program Files\Java\jdk-25.0.3\bin\javac.exe'
$jar = 'C:\Program Files\Java\jdk-25.0.3\bin\jar.exe'

Set-Location $app
Remove-Item classes,dexout,assets,ui.jar,app-unsigned.apk,app-withdex.apk,app-aligned.apk,CarPlay-APP.apk,app.apk,res-compiled.zip -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory classes,dexout,assets | Out-Null
New-Item -ItemType Directory (Join-Path $app 'assets\wallpapers') -Force | Out-Null
Copy-Item (Join-Path $app 'carplay_wallpaper.jpg') (Join-Path $app 'assets\carplay_wallpaper.jpg') -Force
Copy-Item (Join-Path $app 'wallpapers\*.jpg') (Join-Path $app 'assets\wallpapers') -Force
New-Item -ItemType Directory (Join-Path $app 'assets\icons') -Force | Out-Null
Copy-Item (Join-Path $app 'icons\*.png') (Join-Path $app 'assets\icons') -Force
New-Item -ItemType Directory (Join-Path $app 'assets\sounds') -Force | Out-Null
Copy-Item (Join-Path $app 'sounds\*.wav') (Join-Path $app 'assets\sounds') -Force

# --- Bundle daemon + runtime files as APK assets ---------------------------
Copy-Item (Join-Path $carplay 'bin\carplay_usb_daemon') (Join-Path $app 'assets\carplay_usb_daemon') -Force
Copy-Item (Join-Path $carplay 'libcardeck_protocol.so') (Join-Path $app 'assets\libcardeck_protocol.so') -Force
Copy-Item (Join-Path $ocar 'ocarhost.dex') (Join-Path $app 'assets\ocarhost.dex') -Force
Copy-Item (Join-Path $carplay 'scripts\start_carplay_wired.sh') (Join-Path $app 'assets\start_carplay_wired.sh') -Force
Copy-Item (Join-Path $carplay 'scripts\restore_oppo_usb.sh') (Join-Path $app 'assets\restore_oppo_usb.sh') -Force
Copy-Item (Join-Path $carplay 'scripts\restore_phone_resolution.sh') (Join-Path $app 'assets\restore_phone_resolution.sh') -Force
Copy-Item (Join-Path $app 'scripts\apk_session.sh') (Join-Path $app 'assets\apk_session.sh') -Force
Copy-Item (Join-Path $app 'scripts\run_shell_helper.sh') (Join-Path $app 'assets\run_shell_helper.sh') -Force

# --- Compile helper classes + main APK classes -----------------------------
$helperSources = Get-ChildItem (Join-Path $ocar 'src') -Recurse -Filter *.java | ForEach-Object FullName
$appSources = Get-ChildItem (Join-Path $app 'src') -Recurse -Filter *.java | ForEach-Object FullName
$allSources = @($helperSources) + @($appSources)
$ErrorActionPreference = 'Continue'
& $javac -source 11 -target 11 -Xlint:none -nowarn -classpath $androidJar -d classes $allSources 2>&1 | Out-File (Join-Path $app 'javac.log') -Encoding utf8
$javacRc = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
if ($javacRc -ne 0) {
    Get-Content (Join-Path $app 'javac.log') | Select-Object -Last 40
    throw "javac failed rc=$javacRc"
}
& $jar cf ui.jar -C classes .
& (Join-Path $bt 'd8.bat') --lib $androidJar --min-api 29 --output dexout ui.jar | Out-Null

# --- Link manifest/assets/resources, add classes.dex, align and sign ------
$resArgs = @()
if (Test-Path (Join-Path $app 'res')) {
    & (Join-Path $bt 'aapt2.exe') compile --dir (Join-Path $app 'res') -o (Join-Path $app 'res-compiled.zip')
    if ($LASTEXITCODE -ne 0) { throw "aapt2 compile resources failed" }
    $resArgs += @('-R', (Join-Path $app 'res-compiled.zip'))
}
& (Join-Path $bt 'aapt2.exe') link -o app-unsigned.apk -I $androidJar `
    --manifest (Join-Path $app 'AndroidManifest.xml') `
    --min-sdk-version 29 --target-sdk-version 35 -A assets @resArgs
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }
Copy-Item app-unsigned.apk app-withdex.apk -Force
Copy-Item dexout\classes.dex (Join-Path $app 'app-classes.dex') -Force
python -c "import zipfile; z=zipfile.ZipFile('app-withdex.apk','a',zipfile.ZIP_DEFLATED); z.write('dexout/classes.dex','classes.dex'); z.write(r'..\libcardeck_protocol.so','lib/arm64-v8a/libcardeck_protocol.so'); z.close()"
& (Join-Path $bt 'zipalign.exe') -f 4 app-withdex.apk app-aligned.apk | Out-Null
$ErrorActionPreference = 'Continue'
& (Join-Path $bt 'apksigner.bat') sign --ks "$env:USERPROFILE\.android\debug.keystore" `
    --ks-pass pass:android --key-pass pass:android --out app.apk app-aligned.apk 2>&1 | Out-File (Join-Path $app 'sign.log') -Encoding utf8
$ErrorActionPreference = 'Stop'
if (-not (Test-Path app.apk)) { Get-Content sign.log; throw "apksigner failed" }
Copy-Item app.apk CarPlay-APP.apk -Force
Get-Item app.apk, CarPlay-APP.apk, assets\ocarhost.dex | Select-Object Name,Length
