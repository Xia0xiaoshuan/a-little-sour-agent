/**
 * ③ 工作树：跨天做的长任务，做到哪、为什么停、崩了之后从哪接着做。
 *
 * <p>这一页看到的都是磁盘上的运行记录（`GET /api/admin/runs`、`GET /api/admin/runs/<编号>`），
 * 关掉工作台再打开还是同一条。推进/叫停/放行/重试全都走同一个端点：`POST /api/admin/runs`
 * 的 `action`（start / open / drive / cancel / done / fail / retry / approve），
 * 和命令行、对话里的智能体用的是同一个驱动器，不会出现两边各推一步。
 *
 * <p>要人做决定的三件事（叫停、重试、放行）都先说清后果再确认：它们是不可撤销的，
 * 说错一句就会让人把「等确认」当成「已完成」。
 */
import { computed, defineComponent, nextTick, onMounted, onUnmounted, ref } from 'vue/dist/vue.esm-bundler.js'
import {
  Check, ChevronRight, Play, RefreshCw, Square, X,
} from 'lucide-vue-next'
import { errorMessage, request } from './store'

/** 工作树的一个节点：状态、试过几次、结论。 */
type TreeNode = {
  id: string; goal: string; accept: string; status: string; label: string
  attempts: number; result: string; ready: boolean
}
/** 一次运行：进度、结论，以及每一步落到哪儿了。 */
type TreeRun = {
  taskId: string; goal: string; treeId: string; treeVersion: number; channel?: string
  startedAt?: string; finished?: boolean; progress?: string; verdict?: string; nodes?: TreeNode[]
  record?: string; log?: string[]; error?: string
  driving?: boolean; driveHolder?: string; driveUntil?: string; driveStop?: string
}
type Workflow = { file: string; name: string; description: string; error?: string }

/** 仓库里那两棵有名字的树。它们是「回路」不是普通工作流，所以不在工作流清单里，得单独列出来。 */
const namedTrees = [
  {
    name: 'homework-loop', label: '学习通作业回路',
    hint: '读待办 → 归一化课程/标题/截止 → 判断要不要初稿 → 起草（绝不代交）→ 截止跟踪 → 只记录你自己交的。',
  },
  {
    name: 'qq-reply-loop', label: 'QQ 私信回复回路',
    hint: '收件（按编号去重）→ 研判 → 起草 → 等你确认（不确认不发）→ 发送并取回执 → 把确认过的正文回流成示例。'
      + '需要先设好 $env:LIFETWIN_QQ_TOKEN。',
  },
] as const

type PendingAction = { action: 'cancel' | 'retry' | 'approve'; taskId: string; node?: string; what: string; consequence: string }

export default defineComponent({
  components: { Check, ChevronRight, Play, RefreshCw, Square, X },
  setup() {
    const runs = ref<TreeRun[]>([])
    const workflows = ref<Workflow[]>([])
    const runDetail = ref<TreeRun | null>(null)
    const runForm = ref({ goal: '', steps: '', workflow: '', taskId: '' })
    const loading = ref(false)
    const error = ref('')
    const notice = ref('')
    /** 正在等后端回话的那一个动作（按钮跟着转圈，别的按钮先停一下，避免连点两次）。 */
    const busy = ref('')
    /** 正在由这一次点击推进的运行：界面据此显示进度条和「叫停」。 */
    const drivingTask = ref('')
    const driveStartedAt = ref(0)
    const elapsed = ref(0)
    const driveSteps = ref(8)
    /** 需要人点第二下才真的执行的动作，以及它那句后果。 */
    const confirmAction = ref<PendingAction | null>(null)
    const confirmBox = ref<HTMLElement | null>(null)

    /** 确认卡常在卡片下方很远，问完就直接送到眼前，别让人自己找。 */
    function ask(action: PendingAction) {
      confirmAction.value = action
      void nextTick(() => confirmBox.value?.scrollIntoView({ block: 'center', behavior: 'smooth' }))
    }

    let pollTimer: number | undefined
    let secondsTimer: number | undefined

    /** 节点状态的记号：和命令行、运行记录里的那两个符号保持一致，别让人对不上。 */
    function mark(status: string) {
      return ({ DONE: '✓', FAILED: '✗', RUNNING: '▶', WAITING_APPROVAL: '⏸', WAITING_MATERIAL: '…', VERIFY: '?',
        EXECUTABLE: '·' } as Record<string, string>)[status] || '·'
    }

    const waitingNodes = computed(() => (runs.value || [])
      .flatMap(run => (run.nodes || [])
        .filter(node => node.status === 'WAITING_APPROVAL')
        .map(node => ({ taskId: run.taskId, goal: run.goal, node }))))

    /** 流水的正文。模板里不能写带转义的 join('\n')（运行时编译器会把它当成真的换行），所以在这里拼。 */
    const logText = computed(() => (runDetail.value?.log || []).join(String.fromCharCode(10)))

    async function load() {
      if (loading.value) return
      loading.value = true
      error.value = ''
      try {
        const [list, catalog] = await Promise.all([
          request<TreeRun[]>('/api/admin/runs'),
          request<Workflow[]>('/api/admin/workflows'),
        ])
        runs.value = Array.isArray(list) ? list : []
        workflows.value = Array.isArray(catalog) ? catalog : []
        if (runDetail.value) {
          // 详情开着的时候一起刷新，否则列表变了、详情还是旧的。
          await openRun(runDetail.value.taskId)
        }
      } catch (cause) {
        error.value = errorMessage(cause)
      } finally {
        loading.value = false
      }
    }

    /** 打开一条运行：后端会顺手把上次断在执行中的节点收回来（这就是「接着做」）。 */
    async function openRun(taskId: string) {
      try {
        runDetail.value = await request<TreeRun>('/api/admin/runs/' + encodeURIComponent(taskId))
      } catch (cause) {
        error.value = errorMessage(cause)
      }
    }

    /**
     * 落一个动作进运行记录。
     *
     * <p>每一种动作都写进磁盘，所以关掉页面再打开看到的还是同一条；
     * 后端拒绝的理由（前置没做完、已经有人在推、没有可取消的）原样显示出来。
     */
    async function runAction(body: Record<string, unknown>, taskId?: string) {
      const key = String(body.action) + '@' + (taskId || '')
      if (busy.value) return
      busy.value = key
      error.value = ''
      notice.value = ''
      try {
        await request('/api/admin/runs', body)
        const updated = taskId || String(body.taskId || '')
        if (updated) await openRun(updated)
        notice.value = '已更新：' + actionName(String(body.action)) + '。'
        await load()
      } catch (cause) {
        error.value = errorMessage(cause)
      } finally {
        busy.value = ''
        confirmAction.value = null
      }
    }

    function actionName(action: string) {
      return ({
        start: '开了一条新任务', open: '已收回来，可以接着做', drive: '推进了一轮',
        cancel: '已通知驱动器停止', done: '标记为完成', fail: '记成失败', retry: '已重试',
        approve: '已放行',
      } as Record<string, string>)[action] || action
    }

    /** 从工作流或一串子目标开一条长任务。 */
    async function startRun() {
      const steps = runForm.value.steps.split(/[\n;；]/).map(item => item.trim()).filter(Boolean)
      if (!runForm.value.goal.trim()) {
        error.value = '先写清楚这件事最终要交付什么（例如「这周的作业」），再开始。'
        return
      }
      if (!steps.length && !runForm.value.workflow) {
        error.value = '要么写几步（每行一步），要么选一棵树／一个工作流。'
        return
      }
      await runAction({
        action: 'start', goal: runForm.value.goal.trim(), taskId: runForm.value.taskId.trim(),
        steps: runForm.value.workflow ? [] : steps, workflow: runForm.value.workflow || '',
      })
      runForm.value = { goal: '', steps: '', workflow: '', taskId: '' }
    }

    /** 点一棵有名字的树：目标没写就先把话说清楚，写了就真的开起来。 */
    async function startTree(name: string, label: string) {
      if (!runForm.value.goal.trim()) {
        runForm.value.workflow = name
        error.value = '已经选好「' + label + '」。先在下面写清这件事最终要交付什么（例如「这周的作业」），再点一次。'
        return
      }
      runForm.value.workflow = name
      await startRun()
    }

    /**
     * 让它自己往前推：树说轮到哪个节点，就去问模型用这个节点声明的工具做完它。
     *
     * <p>这个请求会一直挂到驱动器停下，所以推进期间每 3 秒重新读一次列表——
     * 只有读到了 `driving`，「叫停」才亮得起来（那是另一个请求，正是它存在的理由）。
     */
    async function drive(taskId: string) {
      if (busy.value || drivingTask.value) return
      drivingTask.value = taskId
      driveStartedAt.value = Date.now()
      elapsed.value = 0
      error.value = ''
      notice.value = '正在推进，需要你确认的节点会停下来等你；点「叫停」会在当前这一步之后停。'
      pollTimer = window.setInterval(() => { void load() }, 3000)
      secondsTimer = window.setInterval(() => { elapsed.value = Math.round((Date.now() - driveStartedAt.value) / 1000) }, 500)
      try {
        await request('/api/admin/runs', { action: 'drive', taskId, maxSteps: driveSteps.value })
        await openRun(taskId)
        await load()
        notice.value = '这一轮推完了。上面那张卡片写着它为什么停下。'
      } catch (cause) {
        error.value = errorMessage(cause)
      } finally {
        stopTimers()
        drivingTask.value = ''
      }
    }

    function stopTimers() {
      if (pollTimer) window.clearInterval(pollTimer)
      if (secondsTimer) window.clearInterval(secondsTimer)
      pollTimer = undefined
      secondsTimer = undefined
    }

    /** 叫停：不可撤销但要人点第二下，因为「它现在停下来」和「它还在往前跑」完全不是一件事。 */
    function askCancel(taskId: string) {
      ask({
        action: 'cancel', taskId, what: '叫停这条运行',
        consequence: '驱动器会在当前这一步之后停下；已完成的节点不会重做，下次还能从这里接着推。',
      })
    }
    /** 重试：把节点退回可执行，让驱动器（或你）再试一次。 */
    function askRetry(taskId: string, node: TreeNode) {
      ask({
        action: 'retry', taskId, node: node.id, what: '重试「' + node.goal + '」',
        consequence: '这个节点会退回可执行状态、连试次数清零，它的旧结论由新的一次覆盖；下游会等它做完。',
      })
    }
    /** 放行：卡在「等你确认」的节点判为通过。 */
    function askApprove(taskId: string, node: TreeNode) {
      ask({
        action: 'approve', taskId, node: node.id, what: '放行「' + node.goal + '」',
        consequence: '这个节点直接判为通过（等于你替它点了头），下游会立刻可以往下走。',
      })
    }

    async function runConfirmed() {
      const action = confirmAction.value
      if (!action) return
      const body: Record<string, unknown> = { action: action.action, taskId: action.taskId }
      if (action.node) body.node = action.node
      // 叫停要留一句为什么：下次看记录的人（包括你自己）得知道是谁停的、为什么。
      if (action.action === 'cancel') body.detail = '工作台上叫停'
      await runAction(body, action.taskId)
    }

    /** 标记一步完成：结论要写下来，否则重启之后没人知道这一步做出了什么。 */
    async function markDone(taskId: string, nodeId: string) {
      const detail = window.prompt('这一步做出了什么？（会写进运行记录，重开之后还查得到）', '') ?? ''
      await runAction({ action: 'done', taskId, node: nodeId, detail }, taskId)
    }
    /** 标记一步做不成：下游会停着等，结论文本会出现在「为什么停」里。 */
    async function markFailed(taskId: string, nodeId: string) {
      const detail = window.prompt('为什么这一步做不成？（写清原因，下次才知道从哪修）', '') ?? ''
      await runAction({ action: 'fail', taskId, node: nodeId, detail }, taskId)
    }

    /** 收回中断的节点并继续：崩溃之后的第一步，也是最常用的那一步。 */
    async function resume(taskId: string) {
      await runAction({ action: 'open', taskId }, taskId)
    }

    function closeDetail() { runDetail.value = null }

    onMounted(load)
    onUnmounted(stopTimers)

    return {
      runs, workflows, runDetail, runForm, loading, error, notice, busy, drivingTask, elapsed, driveSteps,
      confirmAction, confirmBox, namedTrees, waitingNodes, logText, mark, load, openRun, startRun, startTree,
      drive, askCancel, askRetry, askApprove, runConfirmed, markDone, markFailed, resume, closeDetail, actionName,
      cancelConfirm() { confirmAction.value = null },
    }
  },
  template: `
    <section class="collection" aria-label="工作树">
      <div class="surface">
        <div class="surface-head">
          <div>
            <h2>工作树</h2>
            <p class="admin-hint">工作树是「跨天做的长任务」：它记住每一步做到哪、为什么停、崩了之后从哪接着做。
              这里看到的都是磁盘上的运行记录——关掉工作台再打开，看到的还是同一条。</p>
          </div>
          <button class="quiet" type="button" :disabled="loading" @click="load">
            <RefreshCw :size="14"/> {{ loading ? '正在读取…' : '刷新' }}
          </button>
        </div>

        <p v-if="error" class="form-error" role="alert">{{ error }}</p>
        <p v-if="notice" class="notice" role="status"><Check :size="15"/> {{ notice }}</p>

        <!-- 开始一条新任务 -->
        <section class="panel surface-block" aria-label="开始一条新任务">
          <strong>开始一条新任务</strong>
          <div class="admin-form-inline">
            <label>这件事最终要交付什么
              <input v-model="runForm.goal" placeholder="把这周的会议材料整理成会前简报">
            </label>
            <label>一步一步怎么做（每行一步）
              <textarea v-model="runForm.steps" rows="3" placeholder="收集材料&#10;写简报&#10;核验与交付"></textarea>
            </label>
            <label>或者按已有工作流的步骤建
              <select v-model="runForm.workflow">
                <option value="">（不用工作流）</option>
                <option v-for="item in workflows" :key="item.file" :value="item.name">{{ item.name }}</option>
                <option v-for="item in namedTrees" :key="item.name" :value="item.name">{{ item.label }}（{{ item.name }}）</option>
              </select>
            </label>
            <label>任务编号（留空自动生成）<input v-model="runForm.taskId" placeholder="brief-20261202"></label>
          </div>

          <p class="admin-hint">这两棵有名字的树是「学习回路」，直接点它就能开起来——它们是树，不会出现在工作流清单里：</p>
          <div class="columns">
            <article v-for="item in namedTrees" :key="item.name" class="panel admin-card">
              <header><strong>{{ item.label }}</strong><span class="badge">{{ item.name }}</span></header>
              <p class="admin-sub">{{ item.hint }}</p>
              <div class="admin-actions">
                <button class="primary" type="button" :disabled="!!busy || !!drivingTask" @click="startTree(item.name, item.label)">
                  用它开始这条任务
                </button>
              </div>
            </article>
          </div>

          <div class="admin-actions">
            <button class="primary" type="button" :disabled="!!busy || !!drivingTask" @click="startRun">开始这条任务</button>
          </div>
        </section>

        <!-- 等你确认的节点：直接从列表里挑出来，免得一条条翻 -->
        <section v-if="waitingNodes.length" class="panel surface-block" aria-label="等你确认的节点">
          <strong>等你确认的节点（{{ waitingNodes.length }}）</strong>
          <ul class="admin-steps">
            <li v-for="item in waitingNodes" :key="item.taskId + item.node.id">
              {{ item.taskId }} · {{ item.node.id }} {{ item.node.goal }}
              <span class="admin-sub">— 在下面的卡片上点「放行」</span>
            </li>
          </ul>
        </section>

        <p v-if="!runs.length && !loading && !error" class="admin-hint">
          还没有任何运行记录。上面填一件事（或点一棵有名字的树），点「开始这条任务」就有了。
        </p>

        <!-- 运行列表 -->
        <div class="columns">
          <article v-for="item in runs" :key="item.taskId" class="panel admin-card">
            <header>
              <strong>{{ item.goal }}</strong>
              <span class="badge" :class="item.finished ? 'ok' : ''">{{ item.progress || '读取中' }}</span>
              <span v-if="item.driving" class="badge warn">正在推进</span>
            </header>
            <p class="admin-sub">{{ item.taskId }} · 工作树 {{ item.treeId }} v{{ item.treeVersion }}
              <template v-if="item.channel"> · 来自 {{ item.channel }}</template></p>
            <p v-if="item.error">{{ item.error }}</p>
            <template v-else>
              <p class="admin-sub" style="white-space:pre-line">{{ item.verdict }}</p>
              <p v-if="item.driveStop" class="admin-sub" style="white-space:pre-line">驱动：{{ item.driveStop }}</p>
              <ul class="admin-steps">
                <li v-for="node in (item.nodes || [])" :key="node.id">
                  {{ mark(node.status) }} {{ node.goal }}
                  <span class="admin-sub"> — {{ node.label }}<template v-if="node.attempts > 1">（第 {{ node.attempts }} 次尝试）</template><template v-if="node.result">：{{ node.result }}</template></span>
                </li>
              </ul>

              <p v-if="drivingTask === item.taskId" class="notice" role="status">
                正在推进：已用 {{ elapsed }} 秒（本次最多 {{ driveSteps }} 步）。需要你确认的节点会停下来等你。
              </p>

              <div class="admin-actions">
                <label class="run-drive-limits">本次最多
                  <input type="number" v-model.number="driveSteps" min="1" max="20" :disabled="!!busy || !!drivingTask"> 步
                </label>
                <button class="primary" type="button" :disabled="!!busy || !!drivingTask" @click="drive(item.taskId)">
                  <Play :size="14"/> 让它自己往前推
                </button>
                <button v-if="item.driving || drivingTask === item.taskId" class="quiet" type="button" :disabled="!!busy"
                        @click="askCancel(item.taskId)"><Square :size="13"/> 叫停</button>
                <button class="quiet" type="button" :disabled="!!busy || !!drivingTask" @click="openRun(item.taskId)">看运行记录</button>
                <button class="quiet" type="button" :disabled="!!busy || !!drivingTask" @click="resume(item.taskId)">收回中断的节点并继续</button>
              </div>
              <div v-for="node in (item.nodes || [])" :key="'act-' + node.id" class="admin-actions"
                   v-show="node.ready || node.status === 'WAITING_APPROVAL' || node.status === 'FAILED' || node.status === 'RUNNING'">
                <span class="admin-sub">{{ node.id }}</span>
                <button v-if="node.ready" class="quiet" type="button" :disabled="!!busy || !!drivingTask"
                        @click="markDone(item.taskId, node.id)">标记完成</button>
                <button v-if="node.status === 'WAITING_APPROVAL'" class="quiet" type="button" :disabled="!!busy || !!drivingTask"
                        @click="askApprove(item.taskId, node)">放行</button>
                <button v-if="node.status === 'FAILED' || node.status === 'RUNNING'" class="quiet" type="button"
                        :disabled="!!busy || !!drivingTask" @click="askRetry(item.taskId, node)">重试</button>
                <button v-if="node.ready" class="quiet" type="button" :disabled="!!busy || !!drivingTask"
                        @click="markFailed(item.taskId, node.id)">记成失败</button>
              </div>
            </template>
          </article>
        </div>

        <!-- 确认那一栏：说清后果再动手 -->
        <section v-if="confirmAction" ref="confirmBox" class="panel blocked-card" role="alertdialog" aria-label="确认这一步">
          <div class="blocked-head">
            <strong>{{ confirmAction.what }}？</strong>
            <span class="blocked-tool">{{ confirmAction.taskId }}<template v-if="confirmAction.node"> · {{ confirmAction.node }}</template></span>
          </div>
          <p class="blocked-reason">{{ confirmAction.consequence }}</p>
          <div class="blocked-actions">
            <button class="quiet" type="button" :disabled="!!busy || !!drivingTask" @click="cancelConfirm">取消</button>
            <button class="primary" type="button" :disabled="!!busy || !!drivingTask" @click="runConfirmed">确认</button>
          </div>
        </section>

        <!-- 运行记录：磁盘上那份 .md 和流水 -->
        <section v-if="runDetail" class="panel surface-block" aria-label="运行记录">
          <div class="surface-head">
            <div>
              <strong>运行记录 {{ runDetail.taskId }}</strong>
              <p class="admin-hint">下面两段就是磁盘上那份记录：第一段是人读的 <code>.md</code>，第二段是这台机器写下的流水。</p>
            </div>
            <button class="quiet" type="button" @click="closeDetail"><X :size="14"/> 关闭</button>
          </div>
          <p class="admin-sub">目标：{{ runDetail.goal }} · 工作树 {{ runDetail.treeId }} v{{ runDetail.treeVersion }}
            <template v-if="runDetail.startedAt"> · 开始于 {{ runDetail.startedAt }}</template></p>
          <table class="run-nodes" v-if="runDetail.nodes && runDetail.nodes.length">
            <thead>
              <tr><th>节点</th><th>要达成什么</th><th>状态</th><th>试过几次</th><th>结论</th></tr>
            </thead>
            <tbody>
              <tr v-for="node in runDetail.nodes" :key="node.id">
                <td>{{ node.id }}</td>
                <td>{{ node.goal }}<small class="admin-sub">{{ node.accept }}</small></td>
                <td>{{ mark(node.status) }} {{ node.label }}</td>
                <td>{{ node.attempts }}</td>
                <td>{{ node.result || '—' }}</td>
              </tr>
            </tbody>
          </table>
          <pre class="admin-result run-record">{{ runDetail.record || '（这份记录还是空的）' }}</pre>
          <details v-if="runDetail.log && runDetail.log.length">
            <summary>流水（{{ runDetail.log.length }} 行）</summary>
            <pre class="admin-result">{{ logText }}</pre>
          </details>
        </section>
      </div>
    </section>`,
})
