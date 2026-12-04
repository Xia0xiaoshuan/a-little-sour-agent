/**
 * 工作台外壳：左侧栏、顶栏，和五个界面里的四个。
 *
 * <p>界面只有这五个，别的一个都不显示：
 * <ol>
 *   <li>对话 —— {@code chat.ts}（侧栏的历史对话、顶栏的「新建对话」也属于它，所以留在这里）；</li>
 *   <li>多智能体 —— {@code agents.ts}；</li>
 *   <li>工作树 —— {@code runs.ts}；</li>
 *   <li>任务进程 —— {@code processes.ts}；</li>
 *   <li>模型切换 —— {@code model-switch.ts}，顶栏那颗按钮随时可按，不占一页。</li>
 * </ol>
 *
 * <p>对话那一页是 v-show 而不是 v-if：换页不该把一段正在生成的答复、一张等你点的审批卡弄丢。
 * 其余三页是 v-if，切走就停掉它们的轮询。
 */
import { computed, createApp, nextTick, onMounted, onUnmounted, ref, watch } from 'vue/dist/vue.esm-bundler.js'
import {
  Activity, ChevronRight, GitBranch, MessageSquare, Search, SlidersHorizontal, SquarePen, Users,
} from 'lucide-vue-next'
import Chat from './chat'
import Agents from './agents'
import Runs from './runs'
import Processes from './processes'
import ModelSwitch from './model-switch'
import {
  changeChat, currentModelLabel, data, heading, load, loadError, loaded, loading, modelSwitchOpen, navigate,
  openConversation, page, pages, refreshChats, turn, visibleChats,
} from './store'
import './style.css'

/** 每一页的图标：页名在 store.ts 里，图标只跟外壳有关，所以放这。 */
const icons = { chat: MessageSquare, agents: Users, runs: GitBranch, processes: Activity } as const
const navItems = pages.map(item => ({ ...item, icon: icons[item.id] }))

createApp({
  components: {
    Chat, Agents, Runs, Processes, ModelSwitch, Activity, ChevronRight, GitBranch, MessageSquare, Search,
    SlidersHorizontal, SquarePen, Users,
  },
  setup() {
    const main = ref<HTMLElement | null>(null)
    const chatQuery = ref('')
    const filteredChats = computed(() => {
      const query = chatQuery.value.trim().toLocaleLowerCase()
      return visibleChats.value.filter(chat => (chat.title + ' ' + (chat.summary || '')).toLocaleLowerCase().includes(query))
    })

    // 左下角那颗小脸兼做服务状态：离线、思考中、就绪，一眼看得出来。
    const thinkFaces = ['φ(..)', '(｡･ω･｡)ﾉ', '(｀・ω・´)', 'ヽ(•̀ω•́ )ゝ', '(⊙_⊙)？', 'φ(=▽=)', '(￣～￣;)']
    const thinkTick = ref(0)
    const status = computed(() => {
      if (loadError.value) return { face: '(×_×)', label: '本地服务未连接', tone: 'offline' }
      if (turn.value) return { face: thinkFaces[thinkTick.value % thinkFaces.length], label: '思考中…', tone: 'busy' }
      if (loading.value) return { face: '(・_・)?', label: '正在连接', tone: 'busy' }
      if (loaded.value) return { face: '(๑•̀ㅂ•́)✧', label: '就绪', tone: 'online' }
      return { face: '(´-ω-)', label: '待命', tone: 'idle' }
    })
    // 宠物：名字、亲密度（本地持久化），点击会换表情并回一句台词。
    const petName = '小栓'
    const petPlayFaces = ['(￣▽￣)', '(≧▽≦)', '(｡•̀ᴗ-)✧', '(=^-ω-^=)', 'φ(≧ω≦*)♪', '(・∀・)', '(／・ω・)／', '(っ´ω`)ﾉ']
    const petReplies = ['怎么啦？', '哼哼，本小姐在呢', '有事尽管说', '呼……差点睡着 zzz', '再戳我可要生气啦', '陪你玩会儿 φ(=▽=)']
    const petBond = ref(0)
    const petPlayFace = ref('(￣▽￣)')
    const petReply = ref('')
    const petFlash = ref(false)
    let petTimer: number | undefined
    try { petBond.value = Number(localStorage.getItem('lifetwin-pet-bond')) || 0 } catch { /* 可选持久化 */ }
    function pokePet() {
      petBond.value += 1
      petPlayFace.value = petPlayFaces[Math.floor(Math.random() * petPlayFaces.length)]
      petReply.value = petReplies[Math.floor(Math.random() * petReplies.length)]
      petFlash.value = true
      try { localStorage.setItem('lifetwin-pet-bond', String(petBond.value)) } catch { /* 可选持久化 */ }
      if (petTimer) window.clearTimeout(petTimer)
      petTimer = window.setTimeout(() => { petFlash.value = false; petReply.value = '' }, 2200)
    }
    // 心情：随在线时长随机切换，隔一会儿就换一个，不死板。
    const moodPool = [
      { face: '(๑•̀ㅂ•́)✧', label: '元气满满' },
      { face: '(￣▽￣)', label: '心情不错' },
      { face: '(≧▽≦)', label: '开心到转圈' },
      { face: '(´-ω-)', label: '有点放空' },
      { face: '(=＿=)~zzz', label: '犯困了…戳醒我' },
      { face: '(×﹏×)', label: '好无聊…来聊天嘛' },
      { face: '(・∀・)', label: '暗中观察' },
      { face: '(￣^￣)', label: '今天也是高傲的一天' },
    ]
    const petMood = ref(moodPool[Math.floor(Math.random() * moodPool.length)])
    function randomMood() { petMood.value = moodPool[Math.floor(Math.random() * moodPool.length)] }
    // 显示优先级：戳一戳 > 离线/忙碌状态 > 在线心情。
    const displayFace = computed(() => {
      if (petFlash.value) return petPlayFace.value
      if (status.value.tone !== 'online') return status.value.face
      return petMood.value.face
    })
    const displayLabel = computed(() => {
      if (petReply.value) return petReply.value
      if (status.value.tone !== 'online') return status.value.label
      return petMood.value.label
    })

    /** 换页之后把焦点交给主区域：键盘和读屏用户不然会停在刚点的那个按钮上。 */
    watch(page, async value => {
      await nextTick()
      if (value === 'chat') return
      main.value?.focus({ preventScroll: true })
    })

    const faceTimer = window.setInterval(() => { if (turn.value) thinkTick.value++ }, 600)
    const moodTimer = window.setInterval(randomMood, 30000)
    let chatTimer: number | undefined
    onUnmounted(() => {
      if (chatTimer) window.clearInterval(chatTimer)
      window.clearInterval(faceTimer)
      window.clearInterval(moodTimer)
      if (petTimer) window.clearTimeout(petTimer)
    })
    onMounted(() => {
      // 历史对话列表每 5 秒对齐一次：别的地方新开了一段对话，这里也能看见。
      chatTimer = window.setInterval(() => {
        if (document.hidden || loading.value || turn.value || !loaded.value) return
        void refreshChats()
      }, 5000)
      void load()
    })

    return {
      main, chatQuery, filteredChats, navItems, heading, page, navigate, openConversation, changeChat,
      data, loaded, loading, loadError, load, modelSwitchOpen, currentModelLabel, visibleChats, turn,
      status, petName, petBond, displayFace, displayLabel, pokePet,
    }
  },
  template: `
    <a class="skip" href="#content">跳到主内容</a>
    <aside class="shell-sidebar">
      <div class="brand">
        <img class="brand-icon" src="/lifetwin-avatar.png" alt="">
        <div><strong>LifeTwin</strong><small>私人助理工作台</small></div>
      </div>
      <button class="new-chat" type="button" aria-label="新建对话" :disabled="!loaded || loading || !!turn" @click="openConversation()"><SquarePen :size="16"/><span>新建对话</span></button>
      <nav aria-label="助理导航">
        <button v-for="item in navItems" :key="item.id" type="button" :aria-current="page === item.id ? 'page' : undefined" @click="navigate(item.id)">
          <component :is="item.icon" :size="17" :stroke-width="1.7"/><span>{{ item.label }}</span><ChevronRight class="nav-arrow" :size="14"/>
        </button>
      </nav>
      <section class="history-list" aria-label="历史对话">
        <h2>历史对话</h2>
        <label class="history-search"><Search :size="14"/><input v-model="chatQuery" type="search" aria-label="搜索历史对话" placeholder="搜索对话"></label>
        <button v-for="chat in filteredChats" :key="chat.id" type="button" :title="chat.summary || chat.title" :disabled="loading || !!turn" :aria-current="page==='chat' && chat.id===data.session ? 'true' : undefined" @click="openConversation(chat.id)"><MessageSquare :size="14"/><span>{{chat.title}}</span></button>
        <p v-if="chatQuery.trim() && !filteredChats.length" class="history-empty">没有匹配的对话</p>
      </section>
      <div class="pet" :class="'pet-' + status.tone" :title="petName + ' · 亲密度 ' + petBond">
        <button class="pet-face" type="button" :aria-label="'戳一戳 ' + petName" @click="pokePet">{{ displayFace }}</button>
        <span class="pet-bubble" role="status" aria-live="polite">{{ displayLabel }}</span>
        <span class="pet-meta">{{ petName }} <b>♥{{ petBond }}</b></span>
      </div>
    </aside>

    <div class="workspace">
      <header class="topbar">
        <div class="breadcrumb"><span>工作台</span><ChevronRight :size="13"/><h1>{{ heading }}</h1></div>
        <div class="top-actions">
          <select class="mobile-history" v-if="page==='chat' && visibleChats.length > 1" aria-label="切换对话" :value="data.session" :disabled="loading || !!turn" @change="changeChat($event.target.value)">
            <option v-for="chat in visibleChats" :key="chat.id" :value="chat.id">{{chat.title}}</option>
          </select>
          <button class="model-switch-button" type="button" aria-haspopup="dialog" title="换模型、加模型、改访问模式"
                  @click="modelSwitchOpen = true">
            <SlidersHorizontal :size="15"/>
            <span>模型切换</span>
            <b>{{ currentModelLabel }}</b>
            <ChevronRight :size="14"/>
          </button>
        </div>
      </header>

      <main class="main" id="content" tabindex="-1" ref="main">
        <div v-if="loadError" class="connection-error" role="alert">
          <span>{{ loadError }}</span><button type="button" class="quiet" :disabled="loading" @click="load">重试</button>
        </div>

        <!-- ① 对话：常驻不卸载，换页不会打断一轮生成或吞掉待确认的卡片 -->
        <Chat v-show="page === 'chat'" />
        <!-- ② 多智能体 -->
        <Agents v-if="page === 'agents'" />
        <!-- ③ 工作树 -->
        <Runs v-if="page === 'runs'" />
        <!-- ④ 任务进程 -->
        <Processes v-if="page === 'processes'" />
      </main>
    </div>

    <!-- ⑤ 模型切换：顶栏那颗按钮随时能开 -->
    <ModelSwitch />
  `,
}).mount('#app')
