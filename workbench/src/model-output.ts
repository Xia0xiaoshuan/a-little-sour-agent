import MarkdownIt from 'markdown-it'

const markdown = new MarkdownIt({html:false,linkify:false,breaks:true}).disable('image')

/** Common presentation and incremental transport for generated text. */
export class ModelOutput {
  static html(text:string):string {
    return markdown.render(text)
  }

  static async stream<T>(path:string, body:object, update:(text:string)=>void,
    onEvent?:(event:Record<string, any>)=>void):Promise<T> {
    const response=await fetch(path,{method:'POST',headers:{
      'Content-Type':'application/json',Accept:'application/x-ndjson'
    },body:JSON.stringify(body)})
    if(!response.ok)throw Error('服务请求失败（'+response.status+'）')
    if(!response.headers.get('Content-Type')?.includes('application/x-ndjson')){
      const result=await response.json()
      if(result.error)throw Error(result.error)
      return result
    }
    if(!response.body)throw Error('浏览器未收到输出流')
    const reader=response.body.pipeThrough(new TextDecoderStream()).getReader()
    let buffer='', text=''
    try{
      while(true){
        const {value,done}=await reader.read()
        if(done)throw Error('输出中断，请重试')
        buffer+=value
        let split
        while((split=buffer.indexOf('\n'))>=0){
          const line=buffer.slice(0,split).trim()
          buffer=buffer.slice(split+1)
          if(!line)continue
          const event=JSON.parse(line)
          // Non-text events (tool activity, approval requests) are handed to the caller first, so the
          // UI can react while the answer is still being generated.
          if(onEvent)onEvent(event)
          if(event.error)throw Error(event.error)
          if('result' in event)return event.result
          if(event.resetDelta === true){
            text=''
            update(text)
          }
          if(typeof event.delta==='string'){
            text+=event.delta
            update(text)
          }
        }
      }
    }finally{reader.releaseLock()}
  }
}
