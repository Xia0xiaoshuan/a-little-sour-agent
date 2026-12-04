/**
 * ⑤ 模型切换：用哪个模型答话，以及「要不要它每次动手都问我」。
 *
 * <p>它不占一页：顶栏那颗按钮随时可按，因为「换个模型再问一遍」是最常见的动作，
 * 不该让人先去别的页面找。弹窗里三件事，一件一行：
 * <ol>
 *   <li>换模型（只是把选择记在本机，下一次发消息就用它）；</li>
 *   <li>加一个模型（`POST /api/models`，填显示名、接口地址、模型 ID、密钥）；</li>
 *   <li>访问模式（`POST /api/access`）：需我确认 / 完全放开。</li>
 * </ol>
 *
 * <p>不管哪一件，后端拒绝的那句话都原样显示在这里，不自己改写。
 */
import { computed, defineComponent, onMounted, ref, watch } from 'vue/dist/vue.esm-bundler.js'
import { Check, Plus, X, Zap } from 'lucide-vue-next'
import {
  data, errorMessage, fullAccess, loading, model, modelSwitchOpen, request, switchModel, toggleFullAccess,
} from './store'

type ModelConfig = { label: string; baseUrl: string; model: string; apiKey: string }

export default defineComponent({
  components: { Check, Plus, X, Zap },
  setup() {
    const dialog = ref<HTMLDialogElement | null>(null)
    const form = ref<ModelConfig>({ label: '', baseUrl: '', model: '', apiKey: '' })
    const error = ref('')
    const notice = ref('')
    const saving = ref(false)
    const savedId = ref('')
    const showAdd = ref(false)

    const models = computed(() => data.value.models)
    const accessBusy = ref(false)

    watch(modelSwitchOpen, open => {
      const element = dialog.value
      if (!element) return
      if (open && !element.open) element.showModal()
      if (!open && element.open) element.close()
    })

    function close() {
      modelSwitchOpen.value = false
      error.value = ''
      notice.value = ''
    }

    function use(id: string) {
      void switchModel(id)
      notice.value = '下一次发消息就用「' + (models.value.find(item => item.id === id)?.label || id) + '」。'
    }

    async function toggleAccess() {
      if (accessBusy.value) return
      accessBusy.value = true
      error.value = ''
      try {
        await toggleFullAccess()
        notice.value = fullAccess.value
          ? '已改成「完全放开」：写文件和跑命令不再逐次询问（硬红线与本体只读仍然有效）。'
          : '已改成「需我确认」：每次写文件、跑命令都会先问你。'
      } catch (cause) {
        error.value = errorMessage(cause)
      } finally {
        accessBusy.value = false
      }
    }

    async function saveModel() {
      if (saving.value) return
      saving.value = true
      error.value = ''
      notice.value = ''
      try {
        if (!savedId.value) {
          const { id } = await request<{ id: string }>('/api/models', form.value)
          savedId.value = id
          form.value.apiKey = ''
        }
        const { models: refreshed } = await request<{ models: { id: string; label: string }[] }>('/api/assistant')
        if (!refreshed.some(item => item.id === savedId.value)) {
          throw new Error('列表中暂未出现此模型。')
        }
        data.value = { ...data.value, models: refreshed }
        await switchModel(savedId.value)
        notice.value = '模型已保存，并成为当前使用的模型。'
        showAdd.value = false
      } catch (cause) {
        error.value = savedId.value
          ? '模型已保存，暂时无法刷新选择列表。' + errorMessage(cause)
          : errorMessage(cause)
      } finally {
        saving.value = false
      }
    }

    function openAdd() {
      showAdd.value = true
      error.value = ''
      notice.value = ''
    }

    onMounted(() => {
      if (modelSwitchOpen.value) dialog.value?.showModal()
    })

    return {
      dialog, form, error, notice, saving, savedId, showAdd, models, model, fullAccess, accessBusy, loading,
      close, use, toggleAccess, saveModel, openAdd,
      cancel() { modelSwitchOpen.value = false },
    }
  },
  template: `
    <dialog ref="dialog" class="dialog panel model-dialog" aria-labelledby="model-switch-title"
            @close="modelSwitchOpen = false" @cancel="saving && $event.preventDefault()">
      <div class="dialog-heading">
        <h2 id="model-switch-title">模型切换</h2>
        <button class="quiet" type="button" aria-label="关闭" :disabled="saving" @click="close"><X :size="18"/></button>
      </div>

      <p class="admin-hint">换模型只改「下一次由谁来回答」：已经聊过的内容不会重算。
        如果你在别处加过模型，列表里出现可能需要点一下右上角的刷新。</p>

      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <p v-if="notice" class="notice" role="status"><Check :size="15"/> {{ notice }}</p>

      <fieldset class="model-choices" :disabled="loading || saving">
        <legend>用哪个模型</legend>
        <p v-if="!models.length" class="admin-hint">还没有可用的模型。下面「加一个模型」，填好接口地址和密钥即可。</p>
        <label v-for="item in models" :key="item.id" class="model-choice">
          <input type="radio" name="model-choice" :value="item.id" :checked="item.id === model" @change="use(item.id)">
          <span>{{ item.label }}</span>
          <span v-if="item.id === model" class="badge ok">当前</span>
        </label>
      </fieldset>

      <div class="admin-actions">
        <button v-if="!showAdd" class="quiet" type="button" :disabled="saving" @click="openAdd"><Plus :size="14"/> 加一个模型</button>
      </div>

      <form v-if="showAdd" class="admin-form" @submit.prevent="saveModel">
        <p class="admin-hint">请选择信任的中转服务。使用这个模型时，中转服务会收到生成所需的对话或任务上下文。</p>
        <fieldset :disabled="saving || !!savedId">
          <label for="model-label">显示名称</label>
          <input id="model-label" v-model.trim="form.label" required placeholder="DeepSeek V4">
          <label for="model-base-url">服务地址</label>
          <input id="model-base-url" v-model.trim="form.baseUrl" type="url" placeholder="https://example.com/v1" required>
          <label for="model-name">模型 ID</label>
          <input id="model-name" v-model.trim="form.model" required placeholder="deepseek-chat">
          <label for="model-key">API 密钥</label>
          <input id="model-key" v-model.trim="form.apiKey" type="password" autocomplete="new-password" required>
        </fieldset>
        <div class="admin-actions">
          <button class="quiet" type="button" :disabled="saving" @click="showAdd = false">不做这一步</button>
          <button class="primary" type="submit"
                  :disabled="saving || (!savedId && (!form.label || !form.model || !form.apiKey))">
            {{ saving ? '正在保存…' : savedId ? '重试刷新' : '保存并选用' }}
          </button>
        </div>
      </form>

      <section class="access-mode surface-block" aria-label="访问模式">
        <div class="surface-row">
          <strong>访问模式</strong>
          <span class="badge" :class="fullAccess ? 'warn' : 'ok'">{{ fullAccess ? '完全放开' : '需我确认' }}</span>
          <button class="quiet" type="button" :disabled="accessBusy" @click="toggleAccess">
            <Zap :size="14"/> {{ accessBusy ? '正在切换…' : fullAccess ? '改回需我确认' : '改成完全放开' }}
          </button>
        </div>
        <p class="admin-hint">
          {{ fullAccess
            ? '现在写文件、跑命令都不再逐次问你——快，但每一步都会直接改到磁盘。删根目录、强推改写历史这类硬红线仍然会拦，对工作台目录本身的只读也仍然有效。'
            : '现在每次写文件、跑命令都会先弹一个待确认卡片，你点「允许执行」它才动手。慢一点，但每一步你都在场。' }}
        </p>
      </section>

      <div class="admin-actions">
        <button class="primary" type="button" :disabled="saving" @click="close">完成</button>
      </div>
    </dialog>`,
})
