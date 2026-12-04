/**
 * 工作台共用状态：外壳（侧栏/顶栏）与五个界面共读同一份。
 *
 * <p>五个界面各占一个文件：
 * <ul>
 *   <li>{@code chat.ts} —— 对话：会话、消息流、输入框、内联审批、补充信息；</li>
 *   <li>{@code agents.ts} —— 多智能体：智能体与角色清单、当前角色、派活的实时状态与结果；</li>
 *   <li>{@code runs.ts} —— 工作树：运行列表与详情、开始、推进/叫停、人读运行记录；</li>
 *   <li>{@code processes.ts} —— 任务进程：此刻在跑的回合、树驱动、后台定时任务、待确认；</li>
 *   <li>{@code model-switch.ts} —— 模型切换：模型清单、新增模型、访问模式。</li>
 * </ul>
 *
 * <p>这里只放「一个界面改了、另一个界面也要跟着变」的东西：当前会话与消息、当前模型、角色、
 * 正在跑的回合、待确认操作、派活进度。界面自己的临时状态（输入框里的字、展开收起）留在各自文件里，
 * 这样改一个界面不用动别的。
 */
import { computed, ref, shallowRef } from 'vue/dist/vue.esm-bundler.js'

export type Page = 'chat' | 'agents' | 'runs' | 'processes'
export type Model = { id: string; label: string }
export type ChatSummary = { id: string; title: string; summary?: string; empty?: boolean }
export type Message = { role: string; content: string; model?: string; supplemental?: boolean }
export type Assistant = {
  session?: string
  fullAccess?: boolean
  contextUsed?: number
  contextWindow?: number
  contextPercent?: number
  chats?: ChatSummary[]
  models: Model[]
  tasks: unknown[]
  skills: unknown[]
  messages: Message[]
}
export type Role = { id: string; name: string; persona: string; canDelegate: boolean }
/** 一次被拦下的调用：要人点「允许执行」才继续。 */
export type Approval = {
  id: string
  tool: string
  reason: string
  arguments: string
  fields: { label: string; value: string }[]
}
/** 正在生成的那一轮对话。任务进程页据此显示「此刻在跑什么」。 */
export type Turn = { prompt: string; session?: string; model: string; startedAt: number }
/** 一次 team_run 派活里的一个成员：它此刻在调什么工具、结果如何。 */
export type TeamMember = {
  id: string
  name: string
  tool?: string
  risk?: string
  result?: string
  ok?: boolean
  done: boolean
}
export type Team = { total: number; finished: number; members: TeamMember[] }

/** 导航：只有这四页。模型切换在顶栏（随时可按），不占一页——它和「在哪一页」无关。 */
export const pages = [
  { id: 'chat', label: '对话' },
  { id: 'agents', label: '多智能体' },
  { id: 'runs', label: '工作树' },
  { id: 'processes', label: '任务进程' },
] as const

export const page = ref<Page>('chat')
export const data = shallowRef<Assistant>({ models: [], tasks: [], skills: [], messages: [] })
export const loaded = ref(false)
export const loading = ref(false)
export const loadError = ref('')
/** 对话里的错误/失败原因，原样显示后端那句话。 */
export const chatError = ref('')
export const model = ref('')
export const roles = ref<Role[]>([])
export const role = ref('assistant')
export const fullAccess = computed(() => !!data.value.fullAccess)
/** 「模型切换」弹窗开着没有：顶栏按钮开它，对话页缺模型时也开它。 */
export const modelSwitchOpen = ref(false)
/** 正在生成的回合；null 表示此刻没有回合在跑。 */
export const turn = ref<Turn | null>(null)
/** 对话流里等着人点「允许执行」的操作。 */
export const approvals = ref<Approval[]>([])
/** 派活进度与每个成员的当前动作；没在派活时为 null。 */
export const team = ref<Team | null>(null)

export const visibleChats = computed(() => data.value.chats?.filter(c => !c.empty || c.id === data.value.session) || [])

export function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : String(error)
}

export async function request<T>(path: string, body?: object): Promise<T> {
  let response: Response
  try {
    response = await fetch(path, body
      ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }
      : { cache: 'no-store' })
  } catch {
    throw new Error('无法连接本地服务，请检查服务后重试。')
  }
  const result = await response.json().catch(() => null)
  if (!response.ok || result === null) {
    throw new Error(typeof result?.error === 'string' ? result.error : '请求失败，请稍后重试。')
  }
  return result
}

export function modelLabel(id: string) {
  return data.value.models.find(item => item.id === id)?.label || id || '未选模型'
}

export function roleLabel(id: string) {
  return roles.value.find(item => item.id === id)?.name || id
}

/** 顶部「模型切换」按钮上显示的名字。 */
export const currentModelLabel = computed(() => modelLabel(model.value))

/** 记住选过的模型：下次打开还是它。 */
export async function switchModel(id: string) {
  model.value = id
  try {
    localStorage.setItem('lifetwin-model', id)
  } catch {
    // 浏览器可能禁用了本地存储，选中的模型在本次会话里依然有效。
  }
}

export function rememberRole() {
  try {
    localStorage.setItem('lifetwin-role', role.value)
  } catch {
    // 同上。
  }
}

/** 完全放开：写文件和跑命令不再逐次询问（硬红线与本体只读仍然有效）。 */
export async function toggleFullAccess() {
  try {
    const next = !fullAccess.value
    const result = await request<{ full: boolean }>('/api/access', { full: next })
    data.value = { ...data.value, fullAccess: result.full }
  } catch (error) {
    chatError.value = '切换「完全放开」失败：' + errorMessage(error)
  }
}

export async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const initial = await request<Assistant>('/api/assistant')
    const selected = new URLSearchParams(location.hash.slice(1)).get('chat')
    data.value = selected && initial.chats?.some(chat => chat.id === selected) && selected !== initial.session
      ? await request<Assistant>('/api/chats/' + encodeURIComponent(selected)) : initial
    let saved = model.value
    try { saved ||= localStorage.getItem('lifetwin-model') || '' } catch { /* 可选偏好 */ }
    model.value = data.value.models.some(item => item.id === saved) ? saved : data.value.models[0]?.id || ''
    try {
      roles.value = await request<Role[]>('/api/roles')
      let savedRole = role.value
      try { savedRole ||= localStorage.getItem('lifetwin-role') || 'assistant' } catch { /* 可选偏好 */ }
      if (!roles.value.some(item => item.id === savedRole)) savedRole = 'assistant'
      role.value = roles.value.some(item => item.id === savedRole) ? savedRole : roles.value[0]?.id || 'assistant'
    } catch {
      // 没有智能体时后端不返回角色清单；界面上就不显示角色那一段，而不是报错。
      roles.value = []
    }
    loaded.value = true
  } catch (error) {
    loadError.value = errorMessage(error)
  } finally {
    loading.value = false
  }
}

/** 只刷新左侧的历史对话列表：新开一段对话后它会多一行。 */
export async function refreshChats() {
  try {
    const chats = await request<ChatSummary[]>('/api/chat-list')
    data.value = { ...data.value, chats }
  } catch {
    // 断线时保留当前列表，等下一次轮询。
  }
}

export async function changeChat(id?: string) {
  if (turn.value || loading.value) return
  loading.value = true
  chatError.value = ''
  try {
    const updated = id ? await request<Assistant>('/api/chats/' + encodeURIComponent(id))
      : await request<Assistant>('/api/chats', {})
    data.value = updated
    history.replaceState(null, '', '#chat=' + encodeURIComponent(updated.session!))
  } catch (error) {
    chatError.value = errorMessage(error)
  } finally {
    loading.value = false
  }
}

export async function navigate(to: Page) {
  page.value = to
}

/** 打开一段对话（不带 id 就是新建）。 */
export async function openConversation(id?: string) {
  if (loading.value || turn.value) return
  page.value = 'chat'
  if (!id || id !== data.value.session) await changeChat(id)
}

export const heading = computed(() => pages.find(item => item.id === page.value)?.label || '对话')

/** 对话界面注册进来的入口：别的界面要「在对话里问一句」时用它填好输入框。 */
type ChatBridge = { prefill(text: string): void }
let chatBridge: ChatBridge | null = null
export function registerChat(bridge: ChatBridge) { chatBridge = bridge }

export function askInChat(text: string) {
  page.value = 'chat'
  chatBridge?.prefill(text)
}

/** 对话正在忙（有回合在跑或正在切换会话）：这时候不该让它再派一条新消息。 */
export const busy = computed(() => !!turn.value || loading.value)
