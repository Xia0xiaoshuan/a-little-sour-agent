/**
 * ④ 任务进程：此刻到底有什么在跑。
 *
 * <p>只读，不提供任何会改东西的按钮——因为「正在跑」这一页的价值是<b>看清楚</b>，
 * 不是再开一堆开关。它把四件事摊在一起：
 * <ol>
 *   <li>正在生成的对话回合（来自本页的对话流状态）；</li>
 *   <li>工作树驱动器：谁在推、推到什么时候（`GET /api/admin/runs` 的 driving/driveHolder/driveUntil）；</li>
 *   <li>后台/定时任务：下次什么时候跑、上次跑出什么（`GET /api/admin/schedules`）；</li>
 *   <li>等你确认的事：对话里待点的审批，和工作树里卡在「等你确认」的节点。</li>
 * </ol>
 *
 * <p>每 5 秒自己刷新一次；页面切走就停（组件跟着卸载），不在背后空转。
 */
import { computed, defineComponent, onMounted, onUnmounted, ref } from 'vue/dist/vue.esm-bundler.js'
import { Activity, Check, Clock3, RefreshCw } from 'lucide-vue-next'
import { approvals, errorMessage, modelLabel, navigate, request, roleLabel, role, turn } from './store'

type TreeNode = { id: string; goal: string; status: string; label: string; result: string }
type TreeRun = {
  taskId: string; goal: string; treeId: string; treeVersion: number; progress?: string
  finished?: boolean; verdict?: string; nodes?: TreeNode[]; driving?: boolean
  driveHolder?: string; driveUntil?: string; driveStop?: string; error?: string
}
type Schedule = {
  id: string; name: string; prompt: string; role: string; everyMinutes: number; dailyAt: string
  enabled: boolean; lastRun: string; nextRun: string; lastResult: string
}

export default defineComponent({
  components: { Activity, Check, Clock3, RefreshCw },
  setup() {
    const runs = ref<TreeRun[]>([])
    const schedules = ref<Schedule[]>([])
    const error = ref('')
    const loading = ref(false)
    const refreshedAt = ref('')
    const now = ref(Date.now())
    let pollTimer: number | undefined
    let tickTimer: number | undefined

    async function load() {
      if (loading.value) return
      loading.value = true
      try {
        const [list, jobs] = await Promise.all([
          request<TreeRun[]>('/api/admin/runs'),
          request<Schedule[]>('/api/admin/schedules'),
        ])
        runs.value = Array.isArray(list) ? list : []
        schedules.value = Array.isArray(jobs) ? jobs : []
        error.value = ''
        refreshedAt.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
      } catch (cause) {
        // 读不到就说读到什么错，不假装「一切正常」。
        error.value = errorMessage(cause)
      } finally {
        loading.value = false
      }
    }

    const drivingRuns = computed(() => runs.value.filter(item => item.driving))
    /** 没做完、也没在推进的运行：它们停着等人，不是「在跑」，但也是进程的一部分。 */
    const parkedRuns = computed(() => runs.value.filter(item => !item.driving && !item.finished && !item.error))
    const enabledJobs = computed(() => schedules.value.filter(item => item.enabled))
    const pausedJobs = computed(() => schedules.value.filter(item => !item.enabled))
    /** 工作树里卡在「等你确认」的节点。 */
    const waitingNodes = computed(() => runs.value.flatMap(item => (item.nodes || [])
      .filter(node => node.status === 'WAITING_APPROVAL')
      .map(node => ({ taskId: item.taskId, goal: item.goal, node }))))
    const confirmCount = computed(() => approvals.value.length + waitingNodes.value.length)

    /** 这一轮跑了多久：秒数自己走，才知道是「刚发出去」还是「真的卡住了」。 */
    const turnSeconds = computed(() => turn.value
      ? Math.max(0, Math.round((now.value - turn.value.startedAt) / 1000)) : 0)

    function describeSchedule(job: Schedule) {
      if (job.everyMinutes) return '每 ' + job.everyMinutes + ' 分钟'
      if (job.dailyAt) return '每天 ' + job.dailyAt
      return '仅手动'
    }

    function firstLine(text: string) {
      return (text || '').split('\n').filter(line => line.trim())[0] || ''
    }

    onMounted(() => {
      void load()
      pollTimer = window.setInterval(() => { if (!document.hidden) void load() }, 5000)
      tickTimer = window.setInterval(() => { now.value = Date.now() }, 1000)
    })
    onUnmounted(() => {
      if (pollTimer) window.clearInterval(pollTimer)
      if (tickTimer) window.clearInterval(tickTimer)
    })

    return {
      runs, schedules, error, loading, refreshedAt, drivingRuns, parkedRuns, enabledJobs, pausedJobs,
      waitingNodes, confirmCount, turnSeconds, describeSchedule, firstLine, load, navigate,
      turn, approvals, modelLabel, roleLabel, role,
    }
  },
  template: `
    <section class="collection" aria-label="任务进程">
      <div class="surface">
        <div class="surface-head">
          <div>
            <h2>任务进程</h2>
            <p class="admin-hint">这一页只回答一个问题：<b>此刻有什么在跑</b>。它自己每 5 秒刷新一次；
              这里的按钮只负责带你去该去的地方，不会在这里改任何东西。</p>
          </div>
          <div class="surface-row">
            <span v-if="refreshedAt" class="admin-sub">上次刷新 {{ refreshedAt }}</span>
            <button class="quiet" type="button" :disabled="loading" @click="load">
              <RefreshCw :size="14"/> {{ loading ? '正在读…' : '刷新' }}
            </button>
          </div>
        </div>

        <p v-if="error" class="form-error" role="alert">{{ error }}</p>

        <!-- 1. 正在生成的回合 -->
        <section class="panel surface-block" aria-label="正在生成的对话回合">
          <div class="surface-row">
            <Activity :size="15"/>
            <strong>正在生成的回合</strong>
            <span v-if="turn" class="badge warn">进行中</span>
            <span v-else class="badge">空闲</span>
          </div>
          <div v-if="turn">
            <p class="admin-sub">模型 {{ modelLabel(turn.model) }} · 角色 {{ roleLabel(role) }} · 已用 {{ turnSeconds }} 秒</p>
            <p>{{ turn.prompt }}</p>
            <p v-if="approvals.length" class="notice">有 {{ approvals.length }} 个操作在等你点「允许执行」——去「对话」处理。</p>
            <div class="admin-actions">
              <button class="quiet" type="button" @click="navigate('chat')">去对话看这一轮</button>
            </div>
          </div>
          <p v-else class="admin-hint">现在没有正在生成的回合。在「对话」里发一条消息，这里会显示它跑了多久、卡在哪个操作上。</p>
        </section>

        <!-- 2. 工作树驱动器 -->
        <section class="panel surface-block" aria-label="工作树驱动器">
          <div class="surface-row">
            <Check :size="15"/>
            <strong>工作树驱动器</strong>
            <span class="badge" :class="drivingRuns.length ? 'warn' : ''">{{ drivingRuns.length }} 条正在推进</span>
          </div>
          <template v-if="drivingRuns.length">
            <ul class="admin-steps">
              <li v-for="item in drivingRuns" :key="item.taskId">
                {{ item.goal }} <span class="admin-sub">— {{ item.taskId }} · {{ item.progress }}
                  <template v-if="item.driveHolder"> · 由{{ item.driveHolder }}推进</template>
                  <template v-if="item.driveUntil"> · 推到 {{ item.driveUntil }}</template></span>
              </li>
            </ul>
            <div class="admin-actions">
              <button class="quiet" type="button" @click="navigate('runs')">去工作树看 / 叫停</button>
            </div>
          </template>
          <template v-else-if="parkedRuns.length">
            <p class="admin-hint">没有驱动器在推进，但有 {{ parkedRuns.length }} 条运行停着等人——它们不会自己往前走。</p>
            <ul class="admin-steps">
              <li v-for="item in parkedRuns" :key="item.taskId">
                {{ item.goal }} <span class="admin-sub">— {{ item.taskId }} · {{ item.progress || '读取中' }}
                  <template v-if="item.driveStop"> · 上次停下：{{ item.driveStop }}</template></span>
              </li>
            </ul>
            <div class="admin-actions">
              <button class="quiet" type="button" @click="navigate('runs')">去工作树让它自己往前推</button>
            </div>
          </template>
          <p v-else class="admin-hint">还没有停着的运行。去「工作树」开一条长任务，或者用它那两棵有名字的树直接开始。</p>
        </section>

        <!-- 3. 后台/定时任务 -->
        <section class="panel surface-block" aria-label="后台与定时任务">
          <div class="surface-row">
            <Clock3 :size="15"/>
            <strong>后台 / 定时任务</strong>
            <span class="badge">{{ enabledJobs.length }} 个启用中</span>
          </div>
          <ul v-if="enabledJobs.length" class="admin-steps">
            <li v-for="job in enabledJobs" :key="job.id">
              {{ job.name || job.id }}
              <span class="admin-sub">— {{ describeSchedule(job) }}<template v-if="job.nextRun"> · 下次 {{ job.nextRun }}</template>
                <template v-if="job.lastRun"> · 上次 {{ job.lastRun }}<template v-if="firstLine(job.lastResult)">：{{ firstLine(job.lastResult) }}</template></template></span>
            </li>
          </ul>
          <p v-else class="admin-hint">没有启用中的定时任务。它们在对话里建（让它用 schedule_manage 加一个），
            这一页只显示它们什么时候会跑、上次跑出什么。</p>
          <p v-if="pausedJobs.length" class="admin-sub">另有 {{ pausedJobs.length }} 个已暂停。</p>
        </section>

        <!-- 4. 等你确认 -->
        <section class="panel surface-block" aria-label="等你确认的事">
          <div class="surface-row">
            <strong>等你确认的事</strong>
            <span class="badge" :class="confirmCount ? 'warn' : 'ok'">{{ confirmCount }} 件</span>
          </div>
          <template v-if="confirmCount">
            <ul class="admin-steps">
              <li v-for="item in approvals" :key="item.id">
                {{ item.tool }} <span class="admin-sub">— {{ item.reason }}（在「对话」里点允许或拒绝）</span>
              </li>
              <li v-for="item in waitingNodes" :key="item.taskId + item.node.id">
                工作树 {{ item.taskId }} · {{ item.node.id }} {{ item.node.goal }}
                <span class="admin-sub">— 卡在「{{ item.node.label }}」，在「工作树」里点放行</span>
              </li>
            </ul>
            <div class="admin-actions">
              <button v-if="approvals.length" class="quiet" type="button" @click="navigate('chat')">去对话处理</button>
              <button v-if="waitingNodes.length" class="quiet" type="button" @click="navigate('runs')">去工作树放行</button>
            </div>
          </template>
          <p v-else class="admin-hint">没有等你确认的事。需要你点头的操作会先出现在这里，再等你去点允许。</p>
        </section>
      </div>
    </section>`,
})
