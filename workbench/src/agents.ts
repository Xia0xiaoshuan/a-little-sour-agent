/**
 * ② 多智能体：有哪几个专用助手、它们各自在做什么、一次派活的结果。
 *
 * <p>这一页只读不写：清单来自 `GET /api/admin/agents` 与 `GET /api/admin/roles`，
 * 派活的进度来自对话流里的 `team` / `member` / `teamDone` 事件（对话页收到的，记在 store.team）。
 * 编辑智能体、改角色不进界面——那两件事在对话里说一句就行（`agent_manage`）；
 * 这里只负责「看得见」和一个「换角色」的开关，因为换角色是每天都会做的事。
 */
import { computed, defineComponent, onMounted, ref } from 'vue/dist/vue.esm-bundler.js'
import { Bot, RefreshCw } from 'lucide-vue-next'
import {
  askInChat, errorMessage, rememberRole, request, role, roles, team, turn, type TeamMember,
} from './store'

type Agent = {
  id: string; name: string; purpose: string; role: string; workflows: string
  readOnly: boolean; draft: boolean; builtin: boolean
}
type RoleDetail = {
  id: string; name: string; persona: string; tools: string[]
  canDelegate: boolean; maxSteps: number; builtin: boolean
}

export default defineComponent({
  components: { Bot, RefreshCw },
  setup() {
    const agents = ref<Agent[]>([])
    const roleDetails = ref<RoleDetail[]>([])
    const loading = ref(false)
    const error = ref('')

    const drafts = computed(() => agents.value.filter(item => item.draft).length)

    async function load() {
      if (loading.value) return
      loading.value = true
      error.value = ''
      try {
        const [list, detail] = await Promise.all([
          request<Agent[]>('/api/admin/agents'),
          request<RoleDetail[]>('/api/admin/roles'),
        ])
        agents.value = Array.isArray(list) ? list : []
        roleDetails.value = Array.isArray(detail) ? detail : []
      } catch (cause) {
        // 后端说没有启用智能体管理，就原样把这句话摆出来，不自己编一句。
        error.value = errorMessage(cause)
      } finally {
        loading.value = false
      }
    }

    /** 换角色：下一次发消息就生效，所以这里不必重新载入页面。 */
    function useRole(id: string) {
      role.value = id
      rememberRole()
    }

    /** 某个智能体此刻在做的事（来自对话页收到的派活事件）。 */
    function workingOn(id: string): TeamMember | undefined {
      return team.value?.members.find(item => item.id === id)
    }

    /** 派活要在对话里发生：一次派活是模型的判断，不是一个表单能填完的。 */
    function delegateTo(agent: Agent) {
      askInChat('请用 team_run 把这件事派给 ' + agent.name + '（' + agent.id + '）：【在这里写清楚要它做什么】。'
        + '做完把它自己的结论和依据一起告诉我。')
    }

    function publishInChat(agent: Agent) {
      askInChat('请用 agent_manage（action=publish）把智能体「' + agent.name + '」（' + agent.id + '）发布出来，'
        + '然后用一句话告诉我它能做什么、不能做什么。')
    }

    const currentRole = computed(() => roleDetails.value.find(item => item.id === role.value))

    onMounted(load)

    return {
      agents, roleDetails, loading, error, drafts, load, useRole, workingOn, delegateTo, publishInChat,
      currentRole, role, roles, team, turn,
    }
  },
  template: `
    <section class="collection" aria-label="多智能体">
      <div class="surface">
        <div class="surface-head">
          <div>
            <h2>多智能体</h2>
            <p class="admin-hint">智能体是分工好的专用助手：一个角色决定它能碰什么工具，一次派活（team_run）
              把它们同时放出去干活。这一页只读——要新建、改职责或发布草稿，在「对话」里说一句就行。</p>
          </div>
          <button class="quiet" type="button" :disabled="loading" @click="load">
            <RefreshCw :size="14"/> {{ loading ? '正在读取…' : '刷新' }}
          </button>
        </div>

        <p v-if="error" class="form-error" role="alert">{{ error }}</p>

        <!-- 当前对话使用的角色：每天都会换，所以放在最上面 -->
        <section class="panel surface-block" aria-label="当前对话使用的角色">
          <div class="surface-row">
            <strong>当前对话使用的角色</strong>
            <label class="surface-field" v-if="roles.length">
              <span class="sr-only">选择角色</span>
              <select :value="role" :disabled="!!turn" @change="useRole($event.target.value)">
                <option v-for="item in roles" :key="item.id" :value="item.id">{{ item.name }}</option>
              </select>
            </label>
            <span v-else class="admin-sub">后端没有返回可用角色（/api/roles）。</span>
          </div>
          <p class="admin-hint">
            {{ currentRole ? currentRole.persona : '角色决定它能碰什么工具：勾上的工具它才调用得到，没勾的对它来说不存在。' }}
          </p>
          <p class="admin-hint">换完之后下一次发消息就按新角色走。角色的定义（人格、能用的工具、单轮最多几步）
            不放在界面上：它给的是权限边界，改它等于改这套系统的规矩。这一版只能看，不能在这里改。</p>
        </section>

        <!-- 派活：正在做什么、谁先做完 -->
        <section class="panel surface-block" aria-label="派活进度">
          <div class="surface-row">
            <strong>派活进度</strong>
            <span v-if="team" class="badge">成员 {{ team.finished }} / {{ team.total }} 完成</span>
            <span v-else-if="turn" class="badge">正在处理这一轮</span>
          </div>
          <ul v-if="team && team.members.length" class="admin-steps">
            <li v-for="member in team.members" :key="member.id">
              {{ member.name }}
              <span class="admin-sub">
                — <template v-if="member.done">{{ member.ok ? '已完成' : '失败' }}</template>
                <template v-else-if="member.tool">正在用 {{ member.tool }}</template>
                <template v-else>等待中</template>
              </span>
            </li>
          </ul>
          <p v-else-if="turn" class="admin-hint">这一轮还没派活。等它调用 team_run 之后，这里会逐个显示每个成员在用什么工具、
            谁先做完。</p>
          <p v-else class="admin-hint">现在没有派活在进行。去「对话」说一句「用 team_run 把这件事派给你的智能体：…」，
            这里会显示每个成员的当前动作和结果。</p>
        </section>

        <!-- 智能体清单 -->
        <div class="surface-row">
          <strong>智能体（{{ agents.length }}<template v-if="drafts">，其中 {{ drafts }} 个还是草稿</template>）</strong>
        </div>
        <div v-if="!agents.length && !loading && !error" class="panel">
          <p class="empty">后端还没返回任何智能体。点上面的「刷新」重试；如果一直是空的，
            说明这个工作台没有启用智能体管理（/api/admin/agents 会说明原因）。</p>
        </div>
        <div class="columns">
          <article v-for="agent in agents" :key="agent.id" class="panel admin-card">
            <header>
              <Bot :size="15"/>
              <strong>{{ agent.name }}</strong>
              <span v-if="agent.builtin" class="badge">内置</span>
              <span v-if="agent.readOnly" class="badge warn">只读</span>
              <span v-if="agent.draft" class="badge warn">草稿</span>
            </header>
            <p class="admin-sub">{{ agent.id }} · 角色 {{ agent.role }}</p>
            <p>{{ agent.purpose || '（还没写职责）' }}</p>
            <p class="admin-sub">工作流：{{ agent.workflows === '*' ? '全部' : (agent.workflows || '无') }}</p>
            <p v-if="workingOn(agent.id)" class="admin-sub">
              此刻：<template v-if="workingOn(agent.id).done">{{ workingOn(agent.id).ok ? '这次已完成' : '这次失败了' }}</template>
              <template v-else-if="workingOn(agent.id).tool">正在用 {{ workingOn(agent.id).tool }}</template>
              <template v-else>已派活，等待开始</template>
            </p>
            <div class="admin-actions">
              <button v-if="agent.draft" class="quiet" type="button" @click="publishInChat(agent)">让它发布这个草稿</button>
              <button v-else class="quiet" type="button" :disabled="!!turn" @click="delegateTo(agent)"
                      :title="turn ? '这一轮还没结束，等它答完再派' : '把一句话放进对话输入框'">在对话里派活给它</button>
            </div>
          </article>
        </div>

        <!-- 角色清单（只读） -->
        <div class="surface-row"><strong>角色（{{ roleDetails.length }}）</strong></div>
        <div class="columns">
          <article v-for="item in roleDetails" :key="item.id" class="panel admin-card">
            <header>
              <strong>{{ item.name }}</strong>
              <span v-if="item.builtin" class="badge">内置</span>
              <span v-if="item.id === role" class="badge ok">当前在用</span>
            </header>
            <p class="admin-sub">{{ item.id }} · 最多 {{ item.maxSteps }} 步 · {{ item.canDelegate ? '可派活' : '不可派活' }}</p>
            <p>{{ item.persona || '（没有写人格）' }}</p>
            <p class="admin-sub">工具：{{ item.tools.includes('*') ? '全部' : item.tools.join('、') }}</p>
            <div class="admin-actions">
              <button v-if="item.id !== role" class="quiet" type="button" :disabled="!!turn" @click="useRole(item.id)">用作当前角色</button>
            </div>
          </article>
        </div>
      </div>
    </section>`,
})
