$ErrorActionPreference = "Stop"

$checks = @(
    @{ Path = "src/parser.pl"; Marker = "validate_config(Config)" },
    @{ Path = "src/parser.pl"; Marker = "normalize_player(Data," },
    @{ Path = "src/parser.pl"; Marker = "normalize_food(RawFood," },
    @{ Path = "test/all.pl"; Marker = ":- end_tests(strategy)." },
    @{ Path = "src/astar.pl"; Marker = ":- module(astar," },
    @{ Path = "src/strategy.pl"; Marker = ":- module(strategy," }
)

$failed = $false
foreach ($check in $checks) {
    if (-not (Test-Path $check.Path)) {
        Write-Host "MISSING: $($check.Path)" -ForegroundColor Red
        $failed = $true
        continue
    }

    $content = Get-Content -Raw -Encoding UTF8 $check.Path
    if ($content -notmatch [regex]::Escape($check.Marker)) {
        Write-Host "INCOMPLETE: $($check.Path) (missing marker: $($check.Marker))" -ForegroundColor Red
        $failed = $true
    }
}

if ($failed) {
    Write-Host "Bot files are incomplete. Re-extract the full bot archive into a clean folder." -ForegroundColor Red
    exit 1
}

Write-Host "Bot files look complete. Run: swipl -g run_tests -t halt test/all.pl" -ForegroundColor Green
