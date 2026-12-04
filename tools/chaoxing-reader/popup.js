import {readAssignments} from './reader.js'
document.querySelector('#read').onclick = async () => {
  const status = document.querySelector('#status')
  try {
    const [tab] = await chrome.tabs.query({active:true,currentWindow:true})
    if (!/(^|\.)chaoxing\.com$/.test(new URL(tab.url).hostname)) throw Error('请先打开学习通课程作业列表。')
    const frames = await chrome.scripting.executeScript({target:{tabId:tab.id,allFrames:true},func:readAssignments})
    const assignments = frames.flatMap(f => f.result || [])
    if (!assignments.length) throw Error('当前页未识别到作业。请打开课程内的作业列表，或在工作台手工录入。')
    const a = document.createElement('a')
    a.href=URL.createObjectURL(new Blob([JSON.stringify(assignments)],{type:'application/json'}))
    a.download='学习通作业.json'; a.click()
    status.textContent='请在 LifeTwin 任务计划中导入文件并核对课程和时间。'
  } catch(e) {status.textContent=e.message}
}
