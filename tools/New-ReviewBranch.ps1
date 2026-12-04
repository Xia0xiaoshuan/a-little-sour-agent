param(
    [Parameter(Mandatory)][string]$Repository,
    [Parameter(Mandatory)][string]$Report,
    [Parameter(Mandatory)][string]$Branch
)
# Creates a review branch containing one Markdown artifact. No checkout in the user's worktree.
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath $Repository).Path
$source = (Resolve-Path -LiteralPath $Report).Path
if ([IO.Path]::GetExtension($source) -ne '.md') { throw 'Expected a Markdown report' }
if ($Branch -notmatch '^lifetwin/[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$') { throw 'Expected lifetwin/<review-name>' }
$contents = [IO.File]::ReadAllBytes($source)
if ($contents.Length -eq 0 -or $contents.Length -gt 1MB) { throw 'Expected 1 byte to 1 MB of Markdown' }
$workspace = Join-Path ([IO.Path]::GetTempPath()) ('lifetwin-review-' + [guid]::NewGuid())
$emptyHooks = Join-Path ([IO.Path]::GetTempPath()) ('lifetwin-empty-hooks-' + [guid]::NewGuid())
function Invoke-ReviewGit([string]$location, [string[]]$arguments) {
    & git -c "core.hooksPath=$emptyHooks" -c commit.gpgSign=false -C $location @arguments
    if ($LASTEXITCODE -ne 0) { throw "Git operation failed: $($arguments[0])" }
}
$base = Invoke-ReviewGit $repo @('rev-parse','--verify','HEAD')
Invoke-ReviewGit $repo @('worktree','add','--detach',$workspace,$base)
try {
    $destination = Join-Path $workspace 'LIFETWIN-REVIEW.md'
    $stream = [IO.File]::Open($destination,[IO.FileMode]::CreateNew)
    try { $stream.Write($contents,0,$contents.Length) } finally { $stream.Dispose() }
    if ((Get-FileHash -LiteralPath $source).Hash -ne (Get-FileHash -LiteralPath $destination).Hash) { throw 'Verification failed' }
    Invoke-ReviewGit $workspace @('add','--','LIFETWIN-REVIEW.md')
    Invoke-ReviewGit $workspace @('diff','--cached','--check')
    Invoke-ReviewGit $workspace @('commit','-m','Record verified LifeTwin project review')
    $commit = Invoke-ReviewGit $workspace @('rev-parse','HEAD')
    Invoke-ReviewGit $repo @('branch',$Branch,$commit)
    Write-Output "$Branch $commit"
} finally {
    # Only remove the worktree created under the fixed temporary-directory prefix.
    $expectedParent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\','/')
    if ([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($workspace)) -eq $expectedParent -and
        [IO.Path]::GetFileName($workspace) -match '^lifetwin-review-[0-9a-f-]{36}$') {
        Invoke-ReviewGit $repo @('worktree','remove','--force',$workspace)
    }
}
