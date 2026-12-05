<#
.SYNOPSIS
  Creates the iKey AI release signing key once and hands it to GitHub Actions.

.DESCRIPTION
  1. Creates a PKCS12 keystore OUTSIDE the repository (default: %USERPROFILE%\ikey-release\ikey-release.jks).
     An existing keystore is never overwritten: every release must be signed with the same key,
     otherwise phones refuse the update.
  2. Writes keystore.properties in the project root (git-ignored) so local release builds are signed.
  3. If the GitHub CLI is installed and logged in, stores the four repository secrets used by
     .github/workflows/release.yml (KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD).

  Run it yourself in a terminal; it asks for the password and never prints it.
  BACK UP the .jks file and the password (e.g. password manager + USB stick). If either is lost,
  installed copies can no longer be updated.

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\setup-release-signing.ps1
.EXAMPLE
  powershell -ExecutionPolicy Bypass -File tools\setup-release-signing.ps1 -SecretsOnly
#>
param(
    [string]$Repo = "msamikayaa/ikey-ai-android",
    [string]$KeystorePath = (Join-Path $env:USERPROFILE "ikey-release\ikey-release.jks"),
    [string]$Alias = "ikey",
    # Only (re)upload the GitHub secrets for an existing keystore.
    [switch]$SecretsOnly,
    # Create the keystore and keystore.properties but do not touch GitHub.
    [switch]$SkipGitHub
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $PSScriptRoot
$propsPath = Join-Path $projectRoot "keystore.properties"

function Find-Keytool {
    $candidates = @()
    if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME "bin\keytool.exe") }
    $candidates += "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe"
    foreach ($c in $candidates) { if (Test-Path $c) { return $c } }
    $cmd = Get-Command keytool -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "keytool bulunamadı. JDK 17 kurun veya JAVA_HOME ayarlayın."
}

function Read-PlainPassword([string]$prompt) {
    $secure = Read-Host -AsSecureString $prompt
    $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    try { return [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) }
    finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
}

function Find-Gh {
    $cmd = Get-Command gh -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $default = "C:\Program Files\GitHub CLI\gh.exe"
    if (Test-Path $default) { return $default }
    return $null
}

$keytool = Find-Keytool

if ($SecretsOnly) {
    if (-not (Test-Path $KeystorePath)) { throw "Anahtar deposu yok: $KeystorePath" }
    $password = Read-PlainPassword "Anahtar deposu şifresi"
} elseif (Test-Path $KeystorePath) {
    Write-Host "Anahtar deposu zaten var, üzerine yazılmayacak: $KeystorePath" -ForegroundColor Yellow
    $password = Read-PlainPassword "Mevcut anahtar deposunun şifresi"
} else {
    $password = Read-PlainPassword "Yeni anahtar şifresi (en az 8 karakter)"
    $again = Read-PlainPassword "Şifreyi tekrar girin"
    if ($password -ne $again) { throw "Şifreler eşleşmiyor." }
    if ($password.Length -lt 8) { throw "Şifre en az 8 karakter olmalı." }

    New-Item -ItemType Directory -Force (Split-Path -Parent $KeystorePath) | Out-Null
    $env:IKEY_SIGNING_PW = $password
    try {
        # PKCS12 uses one password for the store and the key. Valid for 100 years.
        & $keytool -genkeypair -noprompt -keystore $KeystorePath -storetype PKCS12 `
            -alias $Alias -keyalg RSA -keysize 4096 -validity 36500 `
            -dname "CN=iKey AI, O=iKey AI" `
            -storepass:env IKEY_SIGNING_PW -keypass:env IKEY_SIGNING_PW
        if ($LASTEXITCODE -ne 0) { throw "keytool başarısız oldu ($LASTEXITCODE)." }
    } finally {
        Remove-Item Env:\IKEY_SIGNING_PW -ErrorAction SilentlyContinue
    }
    Write-Host "Anahtar oluşturuldu: $KeystorePath" -ForegroundColor Green
}

# The password must open the keystore before anything is written or uploaded.
$env:IKEY_SIGNING_PW = $password
try {
    $listing = & $keytool -list -v -keystore $KeystorePath -alias $Alias -storepass:env IKEY_SIGNING_PW
    if ($LASTEXITCODE -ne 0) { throw "Şifre veya takma ad ($Alias) yanlış: anahtar deposu açılamadı." }
} finally {
    Remove-Item Env:\IKEY_SIGNING_PW -ErrorAction SilentlyContinue
}
$sha256 = ($listing | Select-String "SHA256:" | Select-Object -First 1)
if ($sha256) { Write-Host ("Sertifika " + $sha256.ToString().Trim()) }

if (-not $SecretsOnly) {
    $storeFile = $KeystorePath -replace '\\', '/'
    $props = @(
        "# Local release signing (git-ignored). Created by tools/setup-release-signing.ps1",
        "storeFile=$storeFile",
        "storePassword=$password",
        "keyAlias=$Alias",
        "keyPassword=$password"
    )
    [IO.File]::WriteAllLines($propsPath, $props, (New-Object Text.UTF8Encoding($false)))
    Write-Host "keystore.properties yazıldı (git'e eklenmez)." -ForegroundColor Green
}

if ($SkipGitHub) {
    Write-Host "GitHub adımı atlandı. Daha sonra: tools\setup-release-signing.ps1 -SecretsOnly"
    return
}

$gh = Find-Gh
if (-not $gh) {
    Write-Host "GitHub CLI yok: 'winget install --id GitHub.cli' ve 'gh auth login' sonrası -SecretsOnly ile tekrar çalıştırın." -ForegroundColor Yellow
    return
}
# Windows PowerShell 5.1 turns redirected native stderr into errors; "Stop" would abort here.
$ErrorActionPreference = "Continue"
& $gh auth status *> $null
$ghStatus = $LASTEXITCODE
$ErrorActionPreference = "Stop"
if ($ghStatus -ne 0) {
    Write-Host "GitHub CLI'de oturum yok: önce 'gh auth login', sonra -SecretsOnly ile tekrar çalıştırın." -ForegroundColor Yellow
    return
}

$base64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($KeystorePath))
$secrets = [ordered]@{
    "KEYSTORE_BASE64"   = $base64
    "KEYSTORE_PASSWORD" = $password
    "KEY_ALIAS"         = $Alias
    "KEY_PASSWORD"      = $password
}
foreach ($name in $secrets.Keys) {
    & $gh secret set $name --repo $Repo --body $secrets[$name]
    if ($LASTEXITCODE -ne 0) { throw "$name gizli değişkeni ayarlanamadı (depo $Repo var mı?)." }
}
Write-Host "GitHub gizli değişkenleri ayarlandı: $Repo" -ForegroundColor Green
Write-Host "UNUTMAYIN: $KeystorePath dosyasını ve şifreyi yedekleyin." -ForegroundColor Yellow
