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
Remove-Item classes,ui.jar,dexout,api-unsigned.apk,api-withdex.apk,api-aligned.apk,carplayui.apk -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory classes,dexout | Out-Null
& (Join-Path $bt 'aapt2.exe') link -o api-unsigned.apk -I $androidJar --manifest AndroidManifest.xml --min-sdk-version 29 --target-sdk-version 35
$ErrorActionPreference = 'Continue'
& $javac -source 11 -target 11 -classpath $androidJar -d classes src\com\n\carplayui\CarPlayHomeActivity.java 2>&1 | Out-Null
$ErrorActionPreference = 'Stop'
& $jar cf ui.jar -C classes .
& (Join-Path $bt 'd8.bat') --lib $androidJar --min-api 29 --output dexout ui.jar
Copy-Item api-unsigned.apk api-withdex.apk -Force
python -c "import zipfile; z=zipfile.ZipFile('api-withdex.apk','a',zipfile.ZIP_DEFLATED); z.write('dexout/classes.dex','classes.dex'); z.close()"
& (Join-Path $bt 'zipalign.exe') -f 4 api-withdex.apk api-aligned.apk | Out-Null
& (Join-Path $bt 'apksigner.bat') sign --ks "$env:USERPROFILE\.android\debug.keystore" --ks-pass pass:android --key-pass pass:android --out carplayui.apk api-aligned.apk 2>&1 | Out-Null
Get-Item carplayui.apk | Select-Object FullName,Length
