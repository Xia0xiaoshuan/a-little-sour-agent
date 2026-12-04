/**
 * ① 对话：会话里的一来一回，以及它中途要说的话。
 *
 * <p>这一页只做一件事——把话发给它、把它的答复和「此刻在做什么」摆出来：
 * 消息流、输入框（可贴图）、计划、执行进度、内联审批（要你点「允许执行」才继续）、
 * 中途补充的信息（steering）。左侧会话列表和顶栏在 main.ts，因为那是外壳；
 * 这里只管这一页里面的东西。
 *
 * <p>保存方式：切走再切回来时，这一页不会丢东西——它在 main.ts 里是 v-show 而不是 v-if，
 * 所以一段正在生成的答复、一张等你点的审批卡都不会因为换了页而消失。
 */
import { computed, defineComponent, nextTick, onMounted, ref, watch } from 'vue/dist/vue.esm-bundler.js'
import {
  ArrowDown, ArrowUp, ArrowUpRight, Check, ChevronDown, ChevronRight, Copy, MessageSquare, ScanLine, X,
} from 'lucide-vue-next'
import { ModelOutput } from './model-output'
import {
  approvals, chatError, data, errorMessage, loaded, loading, model, modelLabel, modelSwitchOpen, navigate,
  page, registerChat, request, role, roleLabel, roles, team, turn, type Message, type TeamMember,
} from './store'

type ProgressState = 'planned' | 'running' | 'succeeded' | 'failed' | 'interrupted'
/** 智能体自己写出来的拆解步骤。状态词汇比工具进度少一档：计划要么没开始、在做、做完、或者卡住。 */
type PlanStep = { title: string; status: 'pending' | 'in_progress' | 'done' | 'failed' }
type ProgressAction = { id: string; phaseId: string; action: string; target?: string; status: ProgressState }
type ProgressPhase = { id: string; label: string; status: ProgressState }
type SupplementalMessage = { id: string; message: string; status: 'queued' | 'applied' }
export const progressLabels: Record<ProgressState, string> = {
  planned: '待执行', running: '进行中', succeeded: '已完成', failed: '失败', interrupted: '已中断',
}

const starters = [
  {
    label: '派给多智能体', icon: MessageSquare,
    description: '让它把一件事拆给几个智能体并行做',
    prompt: '用 team_run 把这件事派给你的智能体一起做：【写清楚要做什么】。做完把每个人的结论和依据一起给我。',
  },
  {
    label: '开一条工作树', icon: MessageSquare,
    description: '跨天做的长任务，进度记进「工作树」',
    prompt: '用 tree_start 开一条工作树，目标是：【写清楚最终要交付什么】。每一步的结论都写进运行记录。',
  },
  {
    label: '规划今天', icon: MessageSquare,
    description: '梳理优先事项和下一步',
    prompt: '帮我梳理今天的优先事项，按顺序给我一个清单，并说清第一步从哪开始。',
  },
] as const

export default defineComponent({
  components: { ArrowDown, ArrowUp, ArrowUpRight, Check, ChevronDown, ChevronRight, Copy, MessageSquare, ScanLine, X },
  setup() {
    const draft = ref('')
    /** 正在等它回答的那句话；非空就表示这一轮还没结束。 */
    const pending = ref('')
    const partial = ref('')
    /** 每段对话各自保存没发出去的字，切走再回来还在。 */
    const unsent = new Map<string, string>()
    const interruptedReplies = ref(new Map<string | undefined, { prompt: string; answer: string; model: string }>())
    const interrupted = computed(() => interruptedReplies.value.get(data.value.session))
    const phases = ref(new Map<string, ProgressPhase>())
    const actions = ref(new Map<string, ProgressAction>())
    const phaseTimeline = computed(() => [...phases.value.values()].map(phase => ({
      ...phase, actions: [...actions.value.values()].filter(action => action.phaseId === phase.id),
    })))
    // 计划是智能体自己写出来的拆解清单，和上面按工具调用聚合的「执行进度」不是一回事：
    // 前者是它打算分几步、每步是否完成，后者是它此刻具体调用了什么。
    const plan = ref<PlanStep[]>([])
    const planNote = ref('')
    /** 计划常驻但可收起：长计划会把对话挤下去。 */
    const planCollapsed = ref(false)
    const planDone = computed(() => plan.value.filter(step => step.status === 'done').length)
    /** 模型不收图片时的说明。它说的是能力边界，不是程序出错，所以不用 error 样式。 */
    const imageNotice = ref('')
    /**
     * 一次被拦下的调用。原来用户只看到两个红字「失败」，既不知道原因也不知道能做什么；
     * 这里连同原因和可做的选择一起摆出来。
     */
    const blocked = ref<{ tool: string; reason: string; kind: string } | null>(null)
    /** 一套重复出现的操作：同样的工具按同样的顺序已经用过 N 次，可以固化成工作流。 */
    const habit = ref<{ readable: string; tools: string[]; signature: string; hits: number } | null>(null)
    const steering = ref(new Map<string, SupplementalMessage>())
    const completedTurn = ref(false)
    const visibleSupplements = computed(() => [...steering.value.values()]
      .filter(item => !completedTurn.value || item.status === 'queued'))
    const sendingSupplement = ref(false)
    const attachments = ref<{ mediaType: string; data: string; preview: string; name: string }[]>([])
    const imageInput = ref<HTMLInputElement | null>(null)
    const MAX_ATTACHMENTS = 4
    const MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024
    const ATTACHMENT_TYPES = ['image/png', 'image/jpeg', 'image/webp', 'image/gif']
    const composer = ref<HTMLTextAreaElement | null>(null)
    const chatScroll = ref<HTMLElement | null>(null)
    const hasScrollGap = ref(false)
    const copied = ref<number | null>(null)

    const emptyChat = computed(() => !data.value.messages.length && !pending.value && !interrupted.value)
    /** 对话太长时主动提醒：自动压缩是有损的，开新对话往往比硬撑更好。 */
    const contextHint = computed(() => {
      const used = data.value.contextPercent ?? 0
      if (used >= 85) return '这段对话已经占满模型上下文，回答质量会明显下降。点左上「新建对话」继续，重要结论先让我写进文件。'
      if (used >= 70) return '这段对话已经比较长了（约 ' + used + '% 上下文），如果接下来是新话题，建议点「新建对话」。'
      return ''
    })
    /** 上下文额度：一直显示已用/总量，而不是等压缩发生时弹一句提示。 */
    const contextUsed = computed(() => data.value.contextUsed ?? 0)
    const contextWindowSize = computed(() => data.value.contextWindow ?? 0)
    const contextShare = computed(() => contextWindowSize.value > 0
      ? Math.min(100, Math.round(contextUsed.value * 100 / contextWindowSize.value)) : 0)
    function kilo(tokens: number) {
      return tokens >= 1000 ? (Math.round(tokens / 100) / 10) + 'k' : String(tokens)
    }
    /** 开聊之前还差什么：只列「不做就用不了」的两件事，每条都说清去哪做。 */
    const setupSteps = computed(() => [
      {
        id: 'model', label: '选一个模型', done: !!model.value,
        hint: model.value ? '已选好：' + modelLabel(model.value) : '点右上角「模型切换」加一个模型并选用',
      },
      {
        id: 'role', label: '选一个角色', done: roles.value.length > 0,
        hint: role.value ? '当前：' + roleLabel(role.value) + '（在「多智能体」页换）' : '在「多智能体」页挑一个角色',
      },
    ])
    const setupPending = computed(() => setupSteps.value.filter(step => !step.done).length)
    /** 临时提示几秒后自己消失，免得一直占着输入框上方那块地方。 */
    function autoDismiss(target: { value: string }, ms: number) {
      watch(target, value => {
        if (!value) return
        window.setTimeout(() => { if (target.value === value) target.value = '' }, ms)
      })
    }

    async function copyAnswer(index: number, content: string) {
      try {
        await navigator.clipboard.writeText(content)
        copied.value = index
      } catch (error) {
        chatError.value = errorMessage(error)
      }
    }

    async function scrollToEnd() {
      await nextTick()
      if (chatScroll.value) chatScroll.value.scrollTop = chatScroll.value.scrollHeight
      hasScrollGap.value = false
    }

    function updateScrollGap() {
      const scroll = chatScroll.value
      hasScrollGap.value = !!scroll && scroll.scrollHeight - scroll.clientHeight - scroll.scrollTop > 96
    }

    function fitComposer() {
      const input = composer.value
      if (!input) return
      input.style.height = 'auto'
      input.style.height = Math.min(input.scrollHeight, 150) + 'px'
    }
    watch(draft, fitComposer, { flush: 'post' })

    /** 换了一段对话：进度、审批、补充信息、草稿都得跟着换，否则会张冠李戴。 */
    watch(() => data.value.session, (next, previous) => {
      if (previous) unsent.set(previous, draft.value)
      phases.value.clear()
      actions.value.clear()
      steering.value = new Map()
      team.value = null
      copied.value = null
      const kept = unsent.get(next || '')
      if (kept !== undefined) draft.value = kept
      void scrollToEnd()
      nextTick(() => composer.value?.focus({ preventScroll: true }))
    })

    function startPrompt(prompt: string) {
      draft.value = draft.value.trim() ? draft.value : prompt
      nextTick(() => composer.value?.focus())
    }
    registerChat({ prefill: startPrompt })

    function askToSaveHabit() {
      const item = habit.value
      if (!item) return
      draft.value = '这套步骤我已经重复做了 ' + item.hits + ' 次：' + item.readable
        + '。请用 workflow_create 把它固化成工作流（名字用英文小写连字符），'
        + '每一步的 arguments 按你刚才实际用的参数写清楚，说明写明白什么时候该用它。'
      habit.value = null
      nextTick(() => composer.value?.focus())
    }

    /** Turn a tool's JSON arguments into rows a non-technical reader can scan. */
    function approvalFields(raw: string): { label: string; value: string }[] {
      try {
        const parsed = JSON.parse(raw)
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
          return Object.entries(parsed).map(([label, value]) => ({
            label,
            value: typeof value === 'string' ? value : JSON.stringify(value, null, 1),
          }))
        }
        if (Array.isArray(parsed)) return parsed.map((item, index) => ({
          label: '第 ' + (index + 1) + ' 项',
          value: typeof item === 'string' ? item : JSON.stringify(item, null, 1),
        }))
      } catch { /* 不是 JSON 就原样展示 */ }
      return [{ label: '参数', value: raw }]
    }

    async function respondApproval(id: string, approve: boolean) {
      approvals.value = approvals.value.filter(item => item.id !== id)
      try {
        await request('/api/approvals/' + encodeURIComponent(id), { approve })
      } catch (error) {
        chatError.value = errorMessage(error)
      }
    }

    /**
     * 被拦下时给的两条出路。
     *
     * 缺能力时最怕的是「它默默失败、用户不知道能怎么办」：这里直接把话替用户说出去，
     * 让它要么换个不违规的做法，要么把缺的那块加装出来。
     */
    function askForAlternative() {
      const item = blocked.value
      if (!item) return
      draft.value = '刚才 ' + item.tool + ' 被拦住了（' + item.reason + '）。别硬来，换一种不违反规则的做法继续，'
        + '如果确实做不了就直接告诉我卡在哪、我需要做什么。'
      blocked.value = null
      nextTick(() => composer.value?.focus())
    }
    function askToAddCapability() {
      const item = blocked.value
      if (!item) return
      draft.value = '我需要一个能力来完成刚才那件事：' + item.tool + '（现在被拦下的原因：'
        + item.reason + '）。请先用 workflow_list 看看有没有现成的工作流能顶上；'
        + '没有的话就用 workflow_create 加装一个能完成它的工作流，并把步骤和需要的参数说清楚。'
      blocked.value = null
      nextTick(() => composer.value?.focus())
    }

    /**
     * 收下用户贴/拖/选的图片。
     *
     * <p>前端先校验一遍，是为了让"太大了""格式不对"立刻显示在输入框上方，
     * 而不是等一次请求往返之后才报错。后端还会再校验一次——前端的校验是体验，不是安全边界。
     */
    async function acceptFiles(files: FileList | File[] | null) {
      if (!files || !files.length) return
      const incoming = Array.from(files)
      for (const file of incoming) {
        if (attachments.value.length >= MAX_ATTACHMENTS) {
          chatError.value = `一次最多附 ${MAX_ATTACHMENTS} 张图片。`
          break
        }
        if (!ATTACHMENT_TYPES.includes(file.type)) {
          chatError.value = `只支持 PNG、JPEG、WebP、GIF 图片（收到的类型：${file.type || '未知'}）。`
          continue
        }
        if (file.size > MAX_ATTACHMENT_BYTES) {
          chatError.value = `单张图片不能超过 ${MAX_ATTACHMENT_BYTES / 1024 / 1024} MB，这张是 ${(file.size / 1024 / 1024).toFixed(1)} MB。`
          continue
        }
        const dataUrl = await new Promise<string>((resolve, reject) => {
          const reader = new FileReader()
          reader.onload = () => resolve(String(reader.result || ''))
          reader.onerror = () => reject(reader.error)
          reader.readAsDataURL(file)
        }).catch(() => '')
        if (!dataUrl) { chatError.value = '读取图片失败，请重试。'; continue }
        const comma = dataUrl.indexOf(',')
        attachments.value = [...attachments.value, {
          mediaType: file.type, data: dataUrl.slice(comma + 1), preview: dataUrl, name: file.name || '截图',
        }]
        chatError.value = ''
      }
      if (imageInput.value) imageInput.value.value = ''
      nextTick(() => composer.value?.focus())
    }

    function onComposerPaste(event: ClipboardEvent) {
      const files = event.clipboardData?.files
      if (files && files.length) {
        event.preventDefault()
        void acceptFiles(files)
      }
    }
    function onComposerDrop(event: DragEvent) {
      const files = event.dataTransfer?.files
      if (files && files.length) {
        event.preventDefault()
        void acceptFiles(files)
      }
    }
    function removeAttachment(index: number) {
      attachments.value = attachments.value.filter((_, i) => i !== index)
    }
    function pickImage() { imageInput.value?.click() }
    /** 模板里不能写 TS 类型断言（运行时编译器不认），所以放成方法。 */
    function acceptFromInput() { void acceptFiles(imageInput.value?.files || null) }

    /** 派活事件：把「谁在做、在做什么、结果如何」记进共享状态，多智能体页也看这一份。 */
    function noteMember(event: { member?: string; memberName?: string }): TeamMember {
      if (!team.value) team.value = { total: 0, finished: 0, members: [] }
      const existing = team.value.members.find(item => item.id === event.member)
      if (existing) {
        if (event.memberName) existing.name = event.memberName
        return existing
      }
      const created: TeamMember = { id: event.member || '?', name: event.memberName || event.member || '?', done: false }
      team.value.members.push(created)
      return created
    }

    async function sendSupplement(content: string) {
      if (sendingSupplement.value) return
      const messages = steering.value
      const session = data.value.session
      sendingSupplement.value = true
      chatError.value = ''
      try {
        const { id } = await request<{ id: string; queued: boolean }>('/api/chat/steer', { session, message: content })
        if (!messages.has(id)) messages.set(id, { id, message: content, status: 'queued' })
        if (data.value.session === session && draft.value.trim() === content) draft.value = ''
        if (!hasScrollGap.value) void scrollToEnd()
      } catch (error) {
        if (data.value.session === session) chatError.value = errorMessage(error)
      } finally {
        sendingSupplement.value = false
      }
    }

    async function send() {
      const content = draft.value.trim()
      // 只有图片没有文字也要能发：用户常常直接甩一张截图问「这是怎么回事」
      if ((!content && !attachments.value.length) || loading.value || sendingSupplement.value) return
      if (pending.value) return sendSupplement(content)
      if (!model.value) return
      // 新的一轮开始：「上一轮被拦下」的卡片和一次性提示都该收起来，它们说的是已经过去的那一步。
      blocked.value = null
      imageNotice.value = ''
      const selectedModel = model.value
      const session = data.value.session
      const sending = attachments.value.map(item => ({ mediaType: item.mediaType, data: item.data }))
      pending.value = content || '（发了一张图片）'
      turn.value = { prompt: pending.value, session, model: selectedModel, startedAt: Date.now() }
      chatError.value = ''
      draft.value = ''
      attachments.value = []
      approvals.value = []
      phases.value.clear()
      actions.value.clear()
      plan.value = []
      planNote.value = ''
      steering.value = new Map()
      completedTurn.value = false
      team.value = null
      void scrollToEnd()
      try {
        const reply = await ModelOutput.stream<{ answer: string; model: string }>('/api/chat',
          { model: selectedModel, message: content, session, role: role.value, images: sending }, text => {
            partial.value = text
            if (!hasScrollGap.value) void scrollToEnd()
          }, (event: Record<string, any>) => {
            if (event.approval) approvals.value = [...approvals.value, { ...event.approval, fields: approvalFields(event.approval.arguments) }]
            if (event.approvalDone) approvals.value = approvals.value.filter(item => item.id !== event.approvalDone)
            if (event.phaseProgress) phases.value.set(event.phaseProgress.id, event.phaseProgress)
            if (event.toolProgress) actions.value.set(event.toolProgress.id, event.toolProgress)
            if (event.plan) {
              if (!plan.value.length) planCollapsed.value = false
              plan.value = Array.isArray(event.plan.steps) ? event.plan.steps : []
              planNote.value = event.plan.note || ''
            }
            if (event.imageUnsupported) {
              imageNotice.value = '图已经发到服务端了，但当前模型不接受图片输入（服务端返回 Unsupported Image）。'
                + '换一个支持视觉的模型，或者把截图里的文字直接贴给我。'
            }
            if (event.compacted) {
              // 不再弹「已压缩」那句话：额度条会自己变短，用户看得到发生了什么。
              data.value = {
                ...data.value,
                contextUsed: event.compacted.after || data.value.contextUsed,
                contextWindow: data.value.contextWindow,
              }
            }
            if (event.habit) {
              habit.value = {
                readable: event.habit.readable || '',
                tools: Array.isArray(event.habit.tools) ? event.habit.tools : [],
                signature: event.habit.signature || '',
                hits: event.habit.hits || 0,
              }
            }
            if (event.blocked) {
              blocked.value = {
                tool: event.blocked.tool || '',
                reason: event.blocked.reason || '',
                kind: event.blocked.kind || '',
              }
            }
            if (Array.isArray(event.steering)) {
              for (const message of event.steering) steering.value.set(message.id, { ...message, status: 'applied' })
            }
            // 派活：总数 → 每个成员的当前工具 → 完成情况。三件事分开记，界面上才看得出「谁在做」。
            if (event.team) {
              team.value = {
                total: event.team.total || 0, finished: 0,
                members: (Array.isArray(event.team.members) ? event.team.members : [])
                  .map((id: string) => ({ id, name: id, done: false })),
              }
            }
            if (event.member) {
              const member = noteMember(event.member)
              if (member) {
                member.tool = event.member.tool?.name || member.tool
                member.risk = event.member.tool?.risk || member.risk
                member.result = event.member.tool?.result || member.result
              }
            }
            if (event.teamDone) {
              const done = event.teamDone
              if (!team.value) team.value = { total: done.total || 0, finished: 0, members: [] }
              team.value.total = done.total || team.value.total
              team.value.finished = done.finished || team.value.finished
              const member = noteMember({ member: done.member, memberName: done.name })
              if (member) { member.done = true; member.ok = !!done.ok }
            }
            if (!hasScrollGap.value) void scrollToEnd()
          })
        const applied: Message[] = [...steering.value.values()]
          .filter(item => item.status === 'applied')
          .map(item => ({ role: 'user', content: item.message, supplemental: true }))
        data.value = {
          ...data.value,
          chats: data.value.chats?.map(chat => chat.id === data.value.session && chat.id !== '@workbench' && !data.value.messages.length
            ? { ...chat, title: content.slice(0, 36) } : chat),
          messages: [...data.value.messages, { role: 'user', content }, ...applied, { role: 'assistant', content: reply.answer, model: reply.model }],
        }
        completedTurn.value = true
        interruptedReplies.value.delete(session)
        // 兜底：模型读不了图时的措辞也可能只出现在答复正文里（旧的非智能体路径不发事件）。
        // 两种情况都要告诉用户这是能力边界，不是程序坏了。
        if (sending.length && /unsupported image|不支持的图片|看不到这张图|无法读取图片|无法查看图片/i.test(reply.answer || '')) {
          imageNotice.value = '图已经发到服务端了，但当前模型不接受图片输入。'
            + '换一个支持视觉的模型，或者把截图里的文字直接贴给我。'
        }
      } catch (error) {
        chatError.value = errorMessage(error)
        const canRestoreDraft = !draft.value && !sendingSupplement.value
        if (canRestoreDraft) draft.value = content
        if (partial.value || !canRestoreDraft || steering.value.size) {
          interruptedReplies.value.set(session, { prompt: content, answer: partial.value, model: selectedModel })
        }
      } finally {
        for (const progress of [...phases.value.values(), ...actions.value.values()]) {
          if (progress.status === 'running' || progress.status === 'planned') progress.status = 'interrupted'
        }
        approvals.value = []
        partial.value = ''
        pending.value = ''
        turn.value = null
        await scrollToEnd()
        composer.value?.focus({ preventScroll: true })
      }
    }

    function onComposerKey(event: KeyboardEvent) {
      if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return
      event.preventDefault()
      void send()
    }

    onMounted(() => {
      // 一次性提示的寿命：够读完，不占地方。错误和「被拦下」不设时限。
      autoDismiss(imageNotice, 12000)
      composer.value?.focus({ preventScroll: true })
    })

    /** 从别的界面切回来：焦点回到输入框，滚动到底——就像推门回来接着说话。 */
    watch(page, async value => {
      if (value !== 'chat') return
      await scrollToEnd()
      composer.value?.focus({ preventScroll: true })
    })

    return {
      // 共享状态
      data, loaded, loading, model, modelLabel, roleLabel, roles, chatError, approvals, turn, team,
      modelSwitchOpen, navigate,
      // 本页状态
      draft, pending, partial, interrupted, progressLabels, phaseTimeline, plan, planNote, planDone, planCollapsed,
      imageNotice, blocked, habit, steering, visibleSupplements, sendingSupplement, attachments, composer,
      chatScroll, hasScrollGap, copied, emptyChat, contextHint, contextUsed, contextWindowSize, contextShare, kilo,
      setupSteps, setupPending, starters,
      // 动作
      send, onComposerKey, sendSupplement, respondApproval, askForAlternative, askToAddCapability, askToSaveHabit,
      copyAnswer, scrollToEnd, updateScrollGap, startPrompt, acceptFiles, acceptFromInput, onComposerPaste,
      onComposerDrop, removeAttachment, pickImage, renderAnswer: ModelOutput.html,
      openSwitchModel() { modelSwitchOpen.value = true },
    }
  },
  template: `
    <section class="chat" :class="{ 'empty-chat': emptyChat }" aria-label="任务对话">
      <!-- 计划常驻在滚动区之外：它说的是「现在做到哪了」，不该被聊天记录滚走。
           但常驻不等于一直占地方——长计划会把对话挤下去，所以给一个收起开关。 -->
      <section v-if="plan.length" class="plan-dock" :class="{ collapsed: planCollapsed }" aria-label="任务拆解">
        <header>
          <button type="button" class="plan-toggle" :aria-expanded="!planCollapsed"
                  :title="planCollapsed ? '展开计划' : '收起计划'"
                  @click="planCollapsed = !planCollapsed">
            <component :is="planCollapsed ? 'ChevronRight' : 'ChevronDown'" :size="14"/>
            <strong>计划</strong>
          </button>
          <span class="plan-count">{{ planDone }} / {{ plan.length }} 步完成</span>
        </header>
        <ol v-if="!planCollapsed" class="plan-steps">
          <li v-for="(step, index) in plan" :key="index" class="plan-step" :class="step.status">
            <span aria-hidden="true" class="plan-marker">
              <Check v-if="step.status === 'done'" :size="12"/>
              <X v-else-if="step.status === 'failed'" :size="12"/>
              <span v-else-if="step.status === 'in_progress'" class="plan-dot"></span>
              <span v-else class="plan-ring"></span>
            </span>
            <span class="plan-title">{{ step.title }}</span>
            <span class="plan-state">{{ {pending:'待办', in_progress:'进行中', done:'已完成', failed:'失败'}[step.status] }}</span>
          </li>
        </ol>
        <p v-if="!planCollapsed && planNote" class="plan-note">{{ planNote }}</p>
      </section>

      <div class="chat-scroll" ref="chatScroll" @scroll.passive="updateScrollGap">
        <div v-if="emptyChat" class="welcome">
          <img class="welcome-icon" src="/lifetwin-avatar.png" alt="">
          <h2>今天想推进什么？</h2>
        </div>
        <div v-else class="transcript" aria-live="polite">
          <article v-for="(item, index) in data.messages" :key="index" class="message" :class="{ user: item.role === 'user' }">
            <img v-if="item.role !== 'user'" class="message-icon" src="/lifetwin-avatar.png" alt="">
            <div class="message-body">
              <div class="message-label">{{ item.role === 'user' ? '你' : 'LifeTwin' }}<span v-if="item.model">{{ modelLabel(item.model) }}</span><span v-if="item.supplemental">补充已纳入本轮</span></div>
              <div v-if="item.role === 'assistant'" class="message-text rendered-answer" v-html="renderAnswer(item.content)"></div>
              <div v-else class="message-text">{{ item.content }}</div>
              <button v-if="item.role === 'assistant'" class="message-action copy-answer" type="button" @click="copyAnswer(index, item.content)"><component :is="copied === index ? 'Check' : 'Copy'" :size="13"/> {{ copied === index ? '已复制' : '复制回复' }}</button>
            </div>
          </article>
          <template v-if="interrupted && !pending">
            <article class="message user"><div class="message-body"><div class="message-label">你</div><div class="message-text">{{ interrupted.prompt }}</div></div></article>
            <article v-if="interrupted.answer" class="message">
              <img class="message-icon" src="/lifetwin-avatar.png" alt="">
              <div class="message-body">
                <div class="message-label">LifeTwin<span>{{ modelLabel(interrupted.model) }}</span><span>输出已中断</span></div>
                <div class="message-text rendered-answer" v-html="renderAnswer(interrupted.answer)"></div>
                <button class="message-action copy-answer" type="button" @click="copyAnswer(-1, interrupted.answer)"><component :is="copied === -1 ? 'Check' : 'Copy'" :size="13"/> {{ copied === -1 ? '已复制' : '复制回复' }}</button>
              </div>
            </article>
          </template>
          <template v-if="pending">
            <article class="message user"><div class="message-body"><div class="message-label">你</div><div class="message-text">{{ pending }}</div></div></article>
          </template>
          <article v-for="item in visibleSupplements" :key="item.id" class="message user">
            <div class="message-body">
              <div class="message-label">你<span>{{ item.status === 'applied' ? '补充已纳入本轮' : pending ? '补充已收到，等待纳入' : '补充未纳入本轮' }}</span></div>
              <div class="message-text">{{ item.message }}</div>
            </div>
          </article>
          <details v-if="phaseTimeline.length || team" class="chat-progress" open>
            <summary>执行进度<span v-if="team">团队成员 {{ team.finished }}/{{ team.total }} 完成</span></summary>
            <ol class="progress-phases">
              <li v-for="phase in phaseTimeline" :key="phase.id">
                <div class="progress-line">
                  <strong>{{ phase.label }}</strong>
                  <span class="progress-state" :class="phase.status">{{ progressLabels[phase.status] }}</span>
                </div>
                <ul v-if="phase.actions.length" class="progress-actions">
                  <li v-for="item in phase.actions" :key="item.id" class="progress-line">
                    <span aria-hidden="true" class="progress-marker" :class="item.status">
                      <Check v-if="item.status === 'succeeded'" :size="12"/>
                      <X v-else-if="item.status === 'failed'" :size="12"/>
                    </span>
                    <span class="progress-action">{{ item.action }}<small v-if="item.target">{{ item.target }}</small></span>
                    <span class="progress-state" :class="item.status">{{ progressLabels[item.status] }}</span>
                  </li>
                </ul>
              </li>
            </ol>
            <ul v-if="team && team.members.length" class="progress-actions">
              <li v-for="member in team.members" :key="member.id" class="progress-line">
                <span aria-hidden="true" class="progress-marker" :class="member.done ? (member.ok ? 'succeeded' : 'failed') : 'running'">
                  <Check v-if="member.done && member.ok" :size="12"/>
                  <X v-else-if="member.done && !member.ok" :size="12"/>
                </span>
                <span class="progress-action">{{ member.name }}<small v-if="member.tool">{{ member.tool }}</small></span>
                <span class="progress-state">{{ member.done ? (member.ok ? '已完成' : '失败') : (member.tool ? '在做 ' + member.tool : '等待中') }}</span>
              </li>
            </ul>
          </details>
          <article v-if="pending" class="message"><img class="message-icon" src="/lifetwin-avatar.png" alt=""><div class="message-body"><div class="message-label">LifeTwin</div><div v-if="partial" class="message-text rendered-answer" v-html="renderAnswer(partial)"></div><div v-else class="waiting-message">正在等待回复<span class="typing"><i></i><i></i><i></i></span></div></div></article>
        </div>
      </div>

      <div class="composer-area">
        <button v-if="hasScrollGap" class="jump" type="button" title="跳到最新消息" aria-label="跳到最新消息" @click="scrollToEnd"><ArrowDown :size="16"/></button>
        <p v-if="chatError" role="alert" class="form-error">{{ chatError }}</p>
        <p v-if="imageNotice" class="notice" role="status">{{ imageNotice }}</p>
        <div v-if="blocked" class="blocked-card" role="status">
          <div class="blocked-head">
            <strong>这一步被拦下了</strong>
            <span class="blocked-tool">{{ blocked.tool }}</span>
          </div>
          <p class="blocked-reason">{{ blocked.reason }}</p>
          <div class="blocked-actions">
            <button type="button" class="quiet" @click="blocked = null">知道了</button>
            <button type="button" class="quiet" @click="askForAlternative">换个做法</button>
            <button type="button" class="primary" @click="askToAddCapability">让它加装这个能力</button>
          </div>
        </div>
        <div v-if="habit" class="habit-card" role="status">
          <div class="blocked-head">
            <strong>这套步骤你已经做过 {{ habit.hits }} 次</strong>
            <span class="blocked-tool">{{ habit.readable }}</span>
          </div>
          <p class="blocked-reason">固化成工作流之后，同样的事下次一条命令就跑完，不用每次重新想顺序。</p>
          <div class="blocked-actions">
            <button type="button" class="quiet" @click="habit = null">不用了</button>
            <button type="button" class="primary" @click="askToSaveHabit">固化成工作流</button>
          </div>
        </div>
        <p v-if="contextHint" class="notice context-hint" role="status">{{ contextHint }}</p>
        <div v-if="approvals.length" class="approval-stack" role="group" aria-label="待确认的操作">
          <article v-for="item in approvals" :key="item.id" class="approval-card">
            <div class="approval-head"><strong>{{ item.tool }}</strong><span>{{ item.reason }}</span></div>
            <dl class="approval-fields">
              <template v-for="field in item.fields" :key="field.label">
                <dt>{{ field.label }}</dt>
                <dd>{{ field.value }}</dd>
              </template>
            </dl>
            <p class="admin-hint">拒绝：这一步不会执行，它会换个做法或停下来问你。允许执行：只放行这一次。</p>
            <div class="approval-actions">
              <button type="button" class="quiet" @click="respondApproval(item.id, false)">拒绝</button>
              <button type="button" class="primary approval-allow" @click="respondApproval(item.id, true)">允许执行</button>
            </div>
          </article>
        </div>
        <form class="composer" @submit.prevent="send" @dragover.prevent @drop.prevent="onComposerDrop">
          <label for="message-input" class="sr-only">{{ pending ? '补充本轮信息' : '发给 LifeTwin 的消息' }}</label>
          <ul v-if="attachments.length" class="composer-attachments" aria-label="待发送的图片">
            <li v-for="(item, index) in attachments" :key="index" class="attachment">
              <img :src="item.preview" :alt="item.name" class="attachment-thumb">
              <button type="button" class="attachment-remove" :aria-label="'移除 ' + item.name"
                      :title="'移除 ' + item.name" @click="removeAttachment(index)"><X :size="12"/></button>
            </li>
          </ul>
          <textarea id="message-input" ref="composer" v-model="draft" rows="1" :placeholder="pending ? '补充本轮信息…' : '发消息给 LifeTwin…（可直接粘贴截图）'" @keydown="onComposerKey" @paste="onComposerPaste"></textarea>
          <input ref="imageInput" type="file" accept="image/png,image/jpeg,image/webp,image/gif" multiple hidden @change="acceptFromInput">
          <div class="composer-tools">
            <button type="button" class="quiet attach" :disabled="attachments.length >= 4 || !!pending" title="附上截图，让 LifeTwin 直接看" @click="pickImage"><ScanLine :size="15"/> 附图</button>
            <span v-if="contextWindowSize" class="context-meter"
                  :class="{ warn: contextShare >= 80 }"
                  :title="'上下文已用 ' + contextUsed + ' / ' + contextWindowSize + ' token。压缩后这里会自己变短。'">
              上下文 {{ kilo(contextUsed) }} / {{ kilo(contextWindowSize) }}
            </span>
            <div class="composer-send"><span class="send-hint">Shift + Enter 换行</span><button type="submit" class="send" :disabled="!model || (!draft.trim() && !attachments.length) || sendingSupplement || loading" :aria-label="pending ? '发送补充信息' : '发送消息'" :title="pending ? '发送补充信息' : '发送消息'"><ArrowUp :size="19" :stroke-width="2.4"/></button></div>
          </div>
        </form>
      </div>

      <section v-if="emptyChat" class="starter-section" aria-label="快捷开始">
        <div v-if="setupPending" class="setup-card panel" aria-label="开始之前还差的事">
          <header>
            <strong>开始之前，还差 {{ setupPending }} 件事</strong>
            <small>做完这些它才真的能替你干活</small>
          </header>
          <ol class="setup-steps">
            <li v-for="step in setupSteps" :key="step.id" :class="{ done: step.done }">
              <span class="setup-mark"><Check v-if="step.done" :size="12"/><span v-else class="setup-ring"></span></span>
              <span class="setup-copy"><strong>{{ step.label }}</strong><small>{{ step.hint }}</small></span>
              <button v-if="!step.done && step.id === 'model'" type="button" class="quiet"
                      @click="openSwitchModel">去切换模型</button>
              <button v-else-if="!step.done && step.id === 'role'" type="button" class="quiet"
                      @click="navigate('agents')">去多智能体</button>
            </li>
          </ol>
        </div>
        <h3>快捷开始</h3>
        <div class="starters">
          <button v-for="item in starters" :key="item.label" type="button" class="starter" @click="startPrompt(item.prompt)">
            <span class="starter-icon"><component :is="item.icon" :size="17"/></span>
            <span class="starter-copy"><strong>{{ item.label }}</strong><small>{{ item.description }}</small></span>
            <ArrowUpRight :size="14" class="starter-arrow"/>
          </button>
        </div>
      </section>
    </section>`,
})
