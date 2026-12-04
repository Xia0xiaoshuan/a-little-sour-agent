$ErrorActionPreference='Stop'
$file=$env:TWIN_DOCUMENT_PATH
$text=$env:TWIN_DOCUMENT_TEXT
switch ($env:TWIN_DOCUMENT_FORMAT) {
 'docx' {
    $app=New-Object -ComObject Word.Application
    try {
        $app.Visible=$false
        $app.DisplayAlerts=0
        $doc=$app.Documents.Add()
        try { $doc.Content.Text=$text; $doc.SaveAs2($file,16) } finally { $doc.Close(0) }
        $doc=$app.Documents.Open($file,$false,$true)
        try { if ($doc.Content.Text.TrimEnd([char]13).Length -eq 0) { throw 'Empty document' } } finally { $doc.Close(0) }
    } finally { $app.Quit() }
 }
 'xlsx' {
    $app=New-Object -ComObject Excel.Application
    try {
        $app.Visible=$false
        $app.DisplayAlerts=$false
        $book=$app.Workbooks.Add()
        try {
            $cell=$book.Worksheets.Item(1).Range('A1')
            $cell.NumberFormat='@'
            $cell.Value2=$text
            $cell.WrapText=$true
            $cell.ColumnWidth=64
            $book.SaveAs($file,51)
        } finally { $book.Close($false) }
        $book=$app.Workbooks.Open($file,0,$true)
        try { $cell=$book.Worksheets.Item(1).Range('A1'); if ($cell.HasFormula -or $cell.Value2 -cne $text) { throw 'Verification failed' } } finally { $book.Close($false) }
    } finally { $app.Quit() }
 }
 'pptx' {
    $app=New-Object -ComObject PowerPoint.Application
    try {
        $deck=$app.Presentations.Add(0)
        try {
            $slide=$deck.Slides.Add(1,2)
            $slide.Shapes.Title.TextFrame.TextRange.Text='LifeTwin'
            $body=$slide.Shapes.Placeholders.Item(2)
            $body.TextFrame.TextRange.Text=$text
            $body.TextFrame2.AutoSize=2
            $deck.SaveAs($file,24)
        } finally { $deck.Close() }
        $deck=$app.Presentations.Open($file,-1,0,0)
        try { if ($deck.Slides.Count -ne 1) { throw 'Verification failed' } } finally { $deck.Close() }
    } finally { $app.Quit() }
 }
 default { throw 'Unsupported format' }
}
