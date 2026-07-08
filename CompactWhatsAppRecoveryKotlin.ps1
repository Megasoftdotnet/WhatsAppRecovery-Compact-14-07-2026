param(
    [string]$ProjectRoot = ".",
    [switch]$Apply
)

$ErrorActionPreference = "Stop"

function Write-Step($msg) {
    Write-Host ""
    Write-Host "==> $msg" -ForegroundColor Cyan
}

function Get-SourceDir($root) {
    $candidate = Join-Path $root "app\src\main\java\com\example\whatsapprecovery"
    if (Test-Path $candidate) { return (Resolve-Path $candidate).Path }

    $matches = Get-ChildItem -Path $root -Recurse -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -like "*app\src\main\java\com\example\whatsapprecovery" }

    if ($matches.Count -gt 0) { return $matches[0].FullName }

    throw "Could not find app\src\main\java\com\example\whatsapprecovery under $root"
}

function Read-KotlinPart($filePath) {
    $text = Get-Content $filePath -Raw

    # Remove package line
    $text = [regex]::Replace($text, '^\s*package\s+com\.example\.whatsapprecovery\s*\r?\n', '', 'Multiline')

    # Collect imports
    $imports = @()
    foreach ($m in [regex]::Matches($text, '^\s*import\s+.+$', 'Multiline')) {
        $imports += $m.Value.Trim()
    }

    # Remove imports from body
    $body = [regex]::Replace($text, '^\s*import\s+.+\r?\n', '', 'Multiline')
    $body = $body.Trim()

    return @{
        Imports = $imports
        Body = $body
    }
}

function New-CombinedFile($sourceDir, $targetName, $sourceNames, $backupDir) {
    $existingFiles = @()

    foreach ($name in $sourceNames) {
        $path = Join-Path $sourceDir $name
        if (Test-Path $path) {
            $existingFiles += (Resolve-Path $path).Path
        }
    }

    if ($existingFiles.Count -eq 0) {
        Write-Host "Skipping $targetName because no matching source files were found." -ForegroundColor Yellow
        return
    }

    $allImports = New-Object System.Collections.Generic.List[string]
    $allBodies = New-Object System.Collections.Generic.List[string]

    foreach ($file in $existingFiles) {
        $part = Read-KotlinPart $file
        foreach ($imp in $part.Imports) {
            if (-not $allImports.Contains($imp)) {
                $allImports.Add($imp)
            }
        }

        $banner = @"

/*
 * ============================================================
 * Source file before compacting: $(Split-Path $file -Leaf)
 * ============================================================
 */
"@
        $allBodies.Add($banner.Trim())
        $allBodies.Add($part.Body)
    }

    $output = New-Object System.Collections.Generic.List[string]
    $output.Add("package com.example.whatsapprecovery")
    $output.Add("")

    foreach ($imp in ($allImports | Sort-Object)) {
        $output.Add($imp)
    }

    $output.Add("")
    foreach ($body in $allBodies) {
        $output.Add($body)
        $output.Add("")
    }

    $targetPath = Join-Path $sourceDir $targetName
    Set-Content -Path $targetPath -Value ($output -join [Environment]::NewLine) -Encoding UTF8

    Write-Host "Created $targetName from:" -ForegroundColor Green
    foreach ($file in $existingFiles) {
        Write-Host "  - $(Split-Path $file -Leaf)"
    }

    foreach ($file in $existingFiles) {
        if ((Split-Path $file -Leaf) -ne $targetName) {
            Move-Item -Path $file -Destination (Join-Path $backupDir (Split-Path $file -Leaf)) -Force
        }
    }
}

Write-Step "Finding project source folder"
$sourceDir = Get-SourceDir $ProjectRoot
Write-Host "Source folder: $sourceDir"

$timestamp = Get-Date -Format "yyyyMMdd_HHmmss"
$backupDir = Join-Path $sourceDir "_kt_backup_before_compact_$timestamp"

if (-not $Apply) {
    Write-Host ""
    Write-Host "Dry run only. No files will be changed." -ForegroundColor Yellow
    Write-Host "To apply changes, run:"
    Write-Host "powershell -ExecutionPolicy Bypass -File .\CompactWhatsAppRecoveryKotlin.ps1 -ProjectRoot `"C:\Users\User\AndroidStudioProjects\WhatsAppRecovery`" -Apply"
    Write-Host ""
    Write-Host "This script will create:"
    Write-Host "  MainActivity.kt"
    Write-Host "  ChatUi.kt"
    Write-Host "  DatabaseLayer.kt"
    Write-Host "  RecoveryCore.kt"
    Write-Host "  AppModels.kt"
    exit 0
}

Write-Step "Creating backup folder"
New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
Write-Host "Backup folder: $backupDir"

Write-Step "Creating compact Kotlin files"

# Keep MainActivity separate because AndroidManifest usually references it directly.
# If MainActivity.kt already exists, it stays as MainActivity.kt.

New-CombinedFile $sourceDir "ChatUi.kt" @(
    "ChatDetailActivity.kt",
    "SenderAdapter.kt",
    "MessageAdapter.kt",
    "ChatGrouping.kt"
) $backupDir

New-CombinedFile $sourceDir "DatabaseLayer.kt" @(
    "DeletedMessage.kt",
    "MessageDao.kt",
    "AppDatabase.kt"
) $backupDir

New-CombinedFile $sourceDir "RecoveryCore.kt" @(
    "NotificationService.kt",
    "WhatsAppMediaStoreObserver.kt",
    "WhatsAppMediaObserver.kt",
    "MediaCorrelationEngine.kt",
    "WhatsAppChatNormalizer.kt",
    "WhatsAppAccessibilityService.kt"
) $backupDir

New-CombinedFile $sourceDir "AppModels.kt" @(
    "BackedUpMedia.kt",
    "MediaKind.kt",
    "ChatItem.kt",
    "SenderItem.kt",
    "AppModels.kt"
) $backupDir

Write-Step "Done"
Write-Host "Now open Android Studio and run: Build > Clean Project, then Build > Rebuild Project." -ForegroundColor Green
Write-Host "If there is an error, your original files are saved in:" -ForegroundColor Yellow
Write-Host $backupDir
Write-Host ""
Write-Host "Important: keep AndroidManifest class names unchanged, for example .MainActivity and .NotificationService."
