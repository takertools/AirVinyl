# GyroVinyl 手动构建脚本（不依赖 Gradle / Android Studio）
#
# 依赖：JDK 17 + Android build-tools 34 + SDK Platform 33 (android.jar)
# 用法：在 PowerShell 里执行  .\build.ps1
#
# 产物：build\GyroVinyl.apk （已签名，可直接安装）

param(
    [string]$Toolchain = "C:\Users\TAKER\AppData\Local\Doubao\User Data\Default\.doubao\agent_mode\workspace\android_build",
    [string]$Project = $PSScriptRoot
)

$ErrorActionPreference = "Stop"

$Jdk    = Join-Path $Toolchain "jdk\jdk-17.0.21.0.2+1"
$Bt     = Join-Path $Toolchain "bt\android-14"
$Plat   = Join-Path $Toolchain "plat\android-13\android.jar"

foreach ($p in @("$Jdk\bin\javac.exe", "$Bt\aapt2.exe", "$Bt\d8.bat", "$Bt\zipalign.exe", "$Bt\apksigner.bat", $Plat)) {
    if (-not (Test-Path -LiteralPath $p)) { throw "缺少工具：$p" }
}

$env:JAVA_HOME = $Jdk
$env:PATH = "$Jdk\bin;$Bt;$env:PATH"

$Out = Join-Path $Project "build"
if (-not ($Out -like "$Project*")) { throw "输出目录异常：$Out" }
if (Test-Path -LiteralPath $Out) { Remove-Item -LiteralPath $Out -Recurse -Force }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
New-Item -ItemType Directory -Force -Path "$Out\gen" | Out-Null
New-Item -ItemType Directory -Force -Path "$Out\classes" | Out-Null
New-Item -ItemType Directory -Force -Path "$Out\dex" | Out-Null

# 1. 编译资源
Write-Host "[1/6] aapt2 compile"
& "$Bt\aapt2.exe" compile --dir "$Project\res" -o "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

# 2. 链接资源 + 生成 R.java
Write-Host "[2/6] aapt2 link"
& "$Bt\aapt2.exe" link -o "$Out\base.apk" -I $Plat `
    --manifest "$Project\AndroidManifest.xml" `
    --java "$Out\gen" --auto-add-overlay `
    --version-code 45 --version-name 5.7 `
    "$Out\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

# 3. 编译 Java
Write-Host "[3/6] javac"
$libs = Get-ChildItem -LiteralPath (Join-Path $Project "libs") -Filter *.jar -ErrorAction SilentlyContinue
$cp = $Plat
foreach ($j in $libs) { $cp = "$cp;$($j.FullName)" }
$files = @()
$files += (Get-ChildItem -LiteralPath "$Project\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$files += (Get-ChildItem -LiteralPath "$Out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& "$Jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn `
    -classpath $cp -d "$Out\classes" $files
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

# 4. 转 dex
Write-Host "[4/6] d8"
& "$Jdk\bin\jar.exe" cf "$Out\classes.jar" -C "$Out\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar 失败" }
$d8Inputs = @("$Out\classes.jar")
foreach ($j in $libs) { $d8Inputs += $j.FullName }
& "$Bt\d8.bat" --release --lib $Plat --min-api 24 --output "$Out\dex" $d8Inputs
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }
if (-not (Test-Path -LiteralPath "$Out\dex\classes.dex")) { throw "没有产出 classes.dex" }

# 5. 打包（把 classes.dex 塞进 aapt2 产出的 apk）
Write-Host "[5/6] package"
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
Copy-Item -LiteralPath "$Out\base.apk" -Destination "$Out\unsigned.apk" -Force
$dexBytes = [IO.File]::ReadAllBytes("$Out\dex\classes.dex")
$zip = [System.IO.Compression.ZipFile]::Open("$Out\unsigned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
    $stream = $entry.Open()
    try { $stream.Write($dexBytes, 0, $dexBytes.Length) } finally { $stream.Dispose() }
} finally {
    $zip.Dispose()
}

& "$Bt\zipalign.exe" -f -p 4 "$Out\unsigned.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

# 6. 签名
Write-Host "[6/6] sign"
$ks = Join-Path $Project "debug.keystore"
if (-not (Test-Path -LiteralPath $ks)) {
    & "$Jdk\bin\keytool.exe" -genkeypair -v -keystore $ks `
        -storepass android -keypass android -alias androiddebugkey `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Android Debug,O=Android,C=US"
    if ($LASTEXITCODE -ne 0) { throw "生成签名证书失败" }
}
& "$Bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias androiddebugkey --min-sdk-version 24 `
    --out "$Out\GyroVinyl.apk" "$Out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign 失败" }

& "$Bt\apksigner.bat" verify --print-certs "$Out\GyroVinyl.apk"

Write-Host ""
Write-Host "构建完成：$Out\GyroVinyl.apk"
Get-Item -LiteralPath "$Out\GyroVinyl.apk" | Select-Object Name, @{n='MB';e={[math]::Round($_.Length/1MB,2)}}
