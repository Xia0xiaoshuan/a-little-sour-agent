// Self-contained so the extension can run it inside a course iframe.
export function readAssignments(root = document, locationUrl = location.href) {
  const base = new URL(locationUrl)
  const results = new Map()
  for (const element of root.querySelectorAll('a[href], [data-workid], [onclick]')) {
    const link = element.getAttribute('href') || element.getAttribute('data') || ''
    const script = element.getAttribute('onclick') || ''
    const inlineUrl = script.match(/['"]([^'"]*[?&](?:workId|workid|courseId|courseid)=[^'"]+)['"]/i)?.[1]
    let url
    try { url = new URL(inlineUrl || link, base) } catch { continue }
    if (!['https:', 'http:'].includes(url.protocol) || !/(^|\.)chaoxing\.com$/i.test(url.hostname)) continue
    const params = new URLSearchParams([...url.searchParams].map(([k,v]) => [k.toLowerCase(),v]))
    const workId = element.getAttribute('data-workid') || params.get('workid') || (/\/work\//i.test(url.pathname) && params.get('id'))
    if (!workId || !/^[\w-]{1,80}$/.test(workId)) continue
    const row = element.closest('li,tr,.work-item,.workItem,.assignment') || element
    const title = (element.getAttribute('title') || row.querySelector('.right-content > p:first-child,.title,.workName,h3,h4')?.textContent || element.textContent || '').trim()
    if (!title) continue
    const content = row.textContent || ''
    const match = content.match(/(?:截止(?:时间|日期)?|结束时间)\s*[：:]?\s*(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?\s+(\d{1,2}):(\d{2})/)
    const due = match ? new Date(match[1]+'-'+match[2].padStart(2,'0')+'-'+match[3].padStart(2,'0')+'T'+match[4].padStart(2,'0')+':'+match[5]+':00+08:00') : null
    const courseId = params.get('courseid') || base.searchParams.get('courseId') || base.searchParams.get('courseid') || ''
    results.set(courseId+'/'+workId,{workId,courseId,course:'',title:title.slice(0,240),due:due && Number.isFinite(+due) ? due.toISOString() : '',instructions:'',done:/已提交|已完成|已批阅|待批阅|已交/.test(row.querySelector('.status')?.textContent || content)})
  }
  return [...results.values()]
}
