param(
    [Parameter(Mandatory)][string]$Report,
    [Parameter(Mandatory)][ValidateSet('xlsx','pptx')][string]$Format,
    [Parameter(Mandatory)][string]$Output
)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $Report).Path
$destination = [IO.Path]::GetFullPath($Output)
if ([IO.Path]::GetExtension($destination) -ne ".$Format") { throw 'Unexpected file extension' }
if (Test-Path -LiteralPath $destination) { throw 'Destination already exists' }
$sections = [ordered]@{}
$current = $null
foreach ($line in [IO.File]::ReadAllLines($source)) {
    if ($line.StartsWith('# ')) {
        $current = $line.Substring(2)
        if ($sections.Contains($current)) { throw 'Project titles must be distinct' }
        $sections[$current] = [Collections.Generic.List[string]]::new()
    } elseif ($null -ne $current -and $line.Trim()) { $sections[$current].Add($line) }
}
if (!$sections.Count) { throw 'Expected a Markdown project review' }
$temp = Join-Path ([IO.Path]::GetDirectoryName($destination)) (([guid]::NewGuid()).ToString()+".$Format")
try {
    if ($Format -eq 'xlsx') {
        $app = New-Object -ComObject Excel.Application
        try {
            $app.Visible=$false
            $app.DisplayAlerts=$false
            $book=$app.Workbooks.Add()
            try {
                $sheet=$book.Worksheets.Item(1)
                $sheet.Name='Evidence'
                $sheet.Columns('A:B').NumberFormat='@'
                $sheet.Cells.Item(1,1)='Project'
                $sheet.Cells.Item(1,2)='Evidence'
                $row=2
                foreach ($item in $sections.GetEnumerator()) {
                    foreach ($entry in $item.Value) {
                        $sheet.Cells.Item($row,1)=[string]$item.Key
                        $sheet.Cells.Item($row,2)=[string]$entry
                        $row++
                    }
                }
                $sheet.Rows.Item(1).Font.Bold=$true
                $sheet.Columns.Item(1).ColumnWidth=24
                $sheet.Columns.Item(2).ColumnWidth=95
                $sheet.UsedRange.WrapText=$true
                $null=$sheet.UsedRange.Rows.AutoFit()
                $book.SaveAs($temp,51)
            } finally { $book.Close($false) }
            $check=$app.Workbooks.Open($temp,0,$true)
            try { if ($check.Worksheets.Item(1).UsedRange.Rows.Count -ne $row-1) { throw 'Row count mismatch' } }
            finally { $check.Close($false) }
        } finally { $app.Quit() }
    } else {
        $app=New-Object -ComObject PowerPoint.Application
        try {
            $deck=$app.Presentations.Add(0)
            try {
                foreach ($item in $sections.GetEnumerator()) {
                    foreach ($entry in $item.Value) {
                        $slide=$deck.Slides.Add($deck.Slides.Count+1,2)
                        $slide.Shapes.Title.TextFrame.TextRange.Text=[string]$item.Key
                        $body=$slide.Shapes.Placeholders.Item(2)
                        $body.TextFrame.TextRange.Text=[string]$entry
                        $body.TextFrame2.AutoSize=2
                    }
                }
                $count=$deck.Slides.Count
                $deck.SaveAs($temp,24)
            } finally { $deck.Close() }
            $check=$app.Presentations.Open($temp,-1,0,0)
            try { if ($check.Slides.Count -ne $count) { throw 'Slide count mismatch' } }
            finally { $check.Close() }
        } finally { $app.Quit() }
    }
    [IO.File]::Move($temp,$destination)
    Write-Output $destination
} finally {
    if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
}
