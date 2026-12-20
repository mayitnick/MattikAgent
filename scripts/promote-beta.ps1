param(
    [string]$Repo      = "mayitnick/MattikAgent",
    [string]$BetaTag   = "",          # если пусто — берём самую свежую бету
    [string]$StableTag = "",          # если пусто — выводим из тега беты (v1.0.0-beta.N -> v1.0.0)
    [string]$Title     = "",          # заголовок стабильного релиза
    [string]$Notes     = "",          # заметки (по умолчанию — заметки беты)
    [switch]$KeepBeta,                # не удалять исходную бету
    [switch]$DryRun                   # только показать, что будет сделано
)

$ErrorActionPreference = "Stop"

# ============================================================================
#  Promote-Beta.ps1 — "повысить" последний бета-релиз до стабильного.
#
#  Использование:
#    .\scripts\promote-beta.ps1                     # последняя бета -> v<версия>
#    .\scripts\promote-beta.ps1 -BetaTag v1.0.0-beta.7
#    .\scripts\promote-beta.ps1 -StableTag v1.0.0 -Title "MattikAgent 1.0.0"
#
#  Что делает:
#   1) Находит последний (или указанный) pre-release с тегом *-beta.*;
#   2) Берёт его JAR-ассет;
#   3) Создаёт (или обновляет) стабильный релиз с этим JAR;
#   4) Удаляет исходную бету (опционально, -KeepBeta).
#
#  Требует: gh (GitHub CLI), авторизованный под `gh auth login`.
# ============================================================================

function Assert-Gh {
    if (-not (Get-Command gh -ErrorAction SilentlyContinue) -and -not (Test-Path "C:\Program Files\GitHub CLI\gh.exe")) {
        throw "GitHub CLI (gh) не найден. Установите https://cli.github.com/ и выполните 'gh auth login'."
    }
}
function Gh {
    $cmd = Get-Command gh -ErrorAction SilentlyContinue
    $exe = if ($cmd) { $cmd.Source } else { "C:\Program Files\GitHub CLI\gh.exe" }
    & $exe @args
}

Assert-Gh

# 1. Находим бета-релиз
if ($BetaTag -eq "") {
    Write-Host "🔍 Ищу последний бета-релиз в $Repo ..."
    $json = Gh release list --repo $Repo --limit 50 --json tagName,isPrerelease,createdAt | ConvertFrom-Json
    $betas = $json | Where-Object { $_.isPrerelease -and $_.tagName -match "-beta\." }
    if (-not $betas) { throw "Бета-релизов не найдено." }
    $BetaTag = ($betas | Sort-Object { [datetime]$_.createdAt } -Descending | Select-Object -First 1).tagName
    Write-Host "   → Найдена бета: $BetaTag"
}

# 2. Проверяем, что бета существует и находим её ассет
$betaInfo = Gh release view $BetaTag --repo $Repo --json tagName,name,body,assets | ConvertFrom-Json
if (-not $betaInfo) { throw "Релиз '$BetaTag' не найден в $Repo." }
$asset = $betaInfo.assets | Where-Object { $_.name -like "*.jar" } | Select-Object -First 1
if (-not $asset) { throw "В бете '$BetaTag' нет JAR-ассета." }

# 3. Определяем стабильный тег
if ($StableTag -eq "") {
    $StableTag = $BetaTag -replace "-beta\..*$", ""
    if ($StableTag -eq $BetaTag) { throw "Не удалось вывести стабильный тег из '$BetaTag'. Укажите -StableTag." }
}
if ($Title -eq "") { $Title = "MattikAgent $($StableTag -replace '^v','')" }
if ($Notes -eq "") { $Notes = "Стабильный релиз (повышен из беты ``$BetaTag``).`n`n$($betaInfo.body)" }

Write-Host "⬆️  Повышаю: $BetaTag  →  $StableTag"
Write-Host "   Заголовок: $Title"
Write-Host "   Ассет:     $($asset.name)"

# Имя стабильного ассета: mattik-agent-<версия>.jar (без -beta.N)
$stableAssetName = $asset.name -replace "-beta\.[^.]*(\.[A-Za-z0-9]+)$", '$1'
Write-Host "   В стабильном релизе: $stableAssetName"

if ($DryRun) {
    Write-Host "🧪 DryRun: ничего не изменено."
    exit 0
}

Write-Host "⬇️  Скачиваю ассет..."
Gh release download $BetaTag --repo $Repo --pattern $asset.name --dir $env:TEMP --clobber
$tmp = Join-Path $env:TEMP $stableAssetName
Move-Item -Force (Join-Path $env:TEMP $asset.name) $tmp

$exists = $false
try { Gh release view $StableTag --repo $Repo *> $null; $exists = $true } catch { $exists = $false }

if ($exists) {
    Write-Host "📦 Стабильный релиз $StableTag уже есть — обновляю ассет..."
    Gh release delete-asset $StableTag $stableAssetName --repo $Repo --yes | Out-Null
    if ($stableAssetName -ne $asset.name) {
        Gh release delete-asset $StableTag $asset.name --repo $Repo --yes 2>$null | Out-Null
    }
    Gh release upload $StableTag $tmp --repo $Repo | Out-Null
} else {
    Write-Host "🆕 Создаю стабильный релиз $StableTag..."
    Gh release create $StableTag $tmp --repo $Repo --title $Title --notes $Notes
}

if (-not $KeepBeta) {
    Write-Host "🗑️  Удаляю исходную бету $BetaTag ..."
    Gh release delete $BetaTag --repo $Repo --yes | Out-Null
}

# 4. Бампнуть патч-версию в pom.xml (v1.0.0 -> 1.0.1), чтобы следующий релиз был 1.0.1
$curVer = $StableTag -replace '^v', ''
if ($curVer -match '^\d+\.\d+\.\d+$') {
    $parts = $curVer.Split('.')
    $nextVer = "$($parts[0]).$($parts[1]).$([int]$parts[2] + 1)"
    if (Test-Path "pom.xml") {
        Write-Host "🔧 Версия pom.xml: $curVer -> $nextVer"
        $pom = [System.IO.File]::ReadAllText((Resolve-Path pom.xml), [System.Text.Encoding]::UTF8)
        $pattern = "(<artifactId>mattik-agent</artifactId>\s*<version>)" + [regex]::Escape($curVer) + "(</version>)"
        if ($pom -match $pattern) {
            $pom = [regex]::Replace($pom, $pattern, "`${1}$nextVer`${2}", 1)
            [System.IO.File]::WriteAllText((Resolve-Path pom.xml), $pom, (New-Object System.Text.UTF8Encoding($false)))
            git add pom.xml
            git commit -m "chore(release): $StableTag"
            git push
            Write-Host "📤 Коммит с новой версией отправлен в main."
        } else {
            Write-Host "⚠️  Не удалось найти версию $curVer в pom.xml — пропускаю бамп."
        }
    } else {
        Write-Host "⚠️  pom.xml не найден рядом — пропускаю бамп версии."
    }
} else {
    Write-Host "⚠️  Тег $StableTag не в формате X.Y.Z — версию не меняю."
}

Write-Host "✅ Готово: $StableTag  https://github.com/$Repo/releases/tag/$StableTag"
