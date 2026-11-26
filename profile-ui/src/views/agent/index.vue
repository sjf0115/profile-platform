<template>
  <div class="agent-page">
    <!-- 左侧：历史会话侧边栏 -->
    <aside class="session-side">
      <div class="side-head">
        <el-button class="new-chat-btn" :icon="Plus" @click="handleNewSession">开启新对话</el-button>
      </div>
      <div class="session-list">
        <template v-if="groupedSessions.length">
          <div v-for="group in groupedSessions" :key="group.label" class="session-group">
            <div class="group-label">{{ group.label }}</div>
            <div
              v-for="s in group.items"
              :key="s.session_id"
              class="session-item"
              :class="{ active: s.session_id === sessionId }"
              :title="s.title"
              @click="handleSwitchSession(s)"
            >
              <span class="session-title">{{ s.title }}</span>
              <el-icon class="session-delete" @click.stop="handleDeleteSession(s)"><Delete /></el-icon>
            </div>
          </div>
        </template>
        <div v-else class="session-empty">暂无历史会话</div>
      </div>
    </aside>

    <!-- 右侧：聊天区 -->
    <div class="agent-chat">
    <!-- 顶部 -->
    <div class="chat-header">
      <div class="chat-title">
        <el-icon size="20" color="#409EFF"><ChatDotRound /></el-icon>
        <span>AI 助手</span>
        <el-tag v-if="sessionId" size="small" type="info" effect="plain" class="session-tag">
          会话 {{ sessionId.slice(0, 8) }}
        </el-tag>
      </div>
      <el-button size="small" :icon="Plus" @click="handleNewSession">开启新对话</el-button>
    </div>

    <!-- 消息区 -->
    <div ref="scrollRef" class="chat-body">
      <div v-if="messages.length === 0" class="chat-empty">
        <el-icon size="46" color="#c0c4cc"><MagicStick /></el-icon>
        <p class="empty-title">你好，我是用户画像平台智能助手</p>
        <p class="empty-desc">我可以帮你完成：创建标签、圈选人群、人群分析、人群投递。</p>
        <div class="quick-list">
          <div
            v-for="q in quickQuestions"
            :key="q"
            class="quick-item"
            @click="handleQuickAsk(q)"
          >
            {{ q }}
          </div>
        </div>
      </div>

      <div v-for="msg in messages" :key="msg.id" class="msg-row" :class="msg.role">
        <!-- 用户 -->
        <template v-if="msg.role === 'user'">
          <div class="bubble user-bubble">{{ msg.content }}</div>
          <el-avatar :size="34" class="avatar user-avatar">{{ userInitial }}</el-avatar>
        </template>

        <!-- 助手 -->
        <template v-else>
          <el-avatar :size="34" :icon="MagicStick" class="avatar bot-avatar" />
          <div class="bot-col">
            <!-- 工具调用步骤 -->
            <div v-if="msg.tools.length" class="tool-steps">
              <div v-for="(t, i) in msg.tools" :key="i" class="tool-step">
                <el-icon v-if="t.state === 'running'" class="is-loading"><Loading /></el-icon>
                <el-icon v-else-if="t.state === 'success'" color="#67c23a"><CircleCheckFilled /></el-icon>
                <el-icon v-else color="#f56c6c"><CircleCloseFilled /></el-icon>
                <span class="tool-name">{{ toolLabel(t.name) }}</span>
                <span class="tool-state">{{ stateLabel(t.state) }}</span>
              </div>
            </div>

            <div class="bubble bot-bubble" :class="{ error: msg.error }">
              <div v-if="msg.content" class="bot-text" v-html="renderMarkdown(msg.content)"></div>
              <span v-if="msg.loading" class="typing">
                <i></i><i></i><i></i>
              </span>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 输入区 -->
    <div class="chat-footer">
      <el-input
        v-model="input"
        type="textarea"
        :rows="2"
        resize="none"
        :disabled="loading"
        placeholder="输入你的需求，Enter 发送，Shift + Enter 换行"
        @keydown="handleKeydown"
      />
      <div class="footer-actions">
        <span class="tip">AI 生成的操作请在执行前确认，写操作会真实变更平台数据。</span>
        <el-button
          v-if="loading"
          type="danger"
          plain
          :icon="CloseBold"
          @click="handleStop"
        >
          停止
        </el-button>
        <el-button
          v-else
          type="primary"
          :icon="Promotion"
          :disabled="!input.trim()"
          @click="handleSend"
        >
          发送
        </el-button>
      </div>
    </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ChatDotRound, MagicStick, Plus, Promotion, CloseBold, Loading,
  CircleCheckFilled, CircleCloseFilled, Delete,
} from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { getLoginUser } from '@/utils/auth'
import {
  streamChat, agentSessionApi,
  type AgentStreamEvent, type AgentSessionInfo,
} from '@/api/agent'
import { marked } from 'marked'
import DOMPurify from 'dompurify'

// GFM 模式：支持表格、删除线等；breaks：单个换行也渲染为换行
marked.use({ gfm: true, breaks: true })

// 渲染助手回复的 Markdown；DOMPurify 消毒防止模型输出中的脚本/危险标签造成 XSS
const renderMarkdown = (text: string) => DOMPurify.sanitize(marked.parse(text, { async: false }))

interface ToolStep {
  name: string
  state: 'running' | 'success' | 'error'
}

interface ChatMsg {
  id: string
  role: 'user' | 'assistant'
  content: string
  tools: ToolStep[]
  loading?: boolean
  error?: boolean
}

const TOOL_LABELS: Record<string, string> = {
  list_entities: '查询实体',
  list_available_datasets: '查询可用数据集',
  list_online_labels: '查询在线标签',
  get_label_operators: '查询标签操作符',
  list_datasources: '查询数据源',
  list_groups: '查询人群',
  list_analyzable_labels: '查询可分析标签',
  create_label: '创建标签',
  estimate_group: '预估人群规模',
  create_group: '创建人群',
  execute_group: '执行人群',
  analyze_label_distribution: '分析标签分布',
  save_group_analysis: '保存人群分析',
  create_export: '创建投递',
  execute_export: '执行投递',
}

const quickQuestions = [
  '有哪些实体和实体标识？',
  '帮我给某实体基于数据集字段创建一个标签',
  '圈出最近购买过 A 商品的高价值用户人群',
  '分析某人群在性别标签上的分布',
]

const messages = ref<ChatMsg[]>([])
const input = ref('')
const loading = ref(false)
const sessionId = ref('')
const scrollRef = ref<HTMLElement | null>(null)

let abortController: AbortController | null = null
let uid = 0
const genId = () => `m_${Date.now()}_${uid++}`

const userInitial = computed(() => {
  const user = getLoginUser()
  const name = user?.user_name || user?.userName || '我'
  return String(name).slice(0, 1)
})

const toolLabel = (name: string) => TOOL_LABELS[name] || name
const stateLabel = (state: ToolStep['state']) =>
  state === 'running' ? '调用中' : state === 'success' ? '完成' : '失败'

function scrollToBottom() {
  nextTick(() => {
    const el = scrollRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

watch(() => messages.value.map((m) => m.content.length + m.tools.length), scrollToBottom)

function handleKeydown(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault()
    handleSend()
  }
}

function handleQuickAsk(q: string) {
  input.value = q
  handleSend()
}

function handleNewSession() {
  handleStop()
  messages.value = []
  sessionId.value = ''
}

// ===== 历史会话侧边栏 =====
const sessions = ref<AgentSessionInfo[]>([])

/** 侧边栏时间分组（DeepSeek 形态：今天 / 7 天内 / 30 天内 / 更早） */
const groupedSessions = computed(() => {
  const now = new Date()
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  const groups: { label: string; items: AgentSessionInfo[] }[] = [
    { label: '今天', items: [] },
    { label: '7 天内', items: [] },
    { label: '30 天内', items: [] },
    { label: '更早', items: [] },
  ]
  for (const s of sessions.value) {
    const t = s.last_active_at || 0
    if (t >= startOfToday) groups[0].items.push(s)
    else if (startOfToday - t < 7 * 86400000) groups[1].items.push(s)
    else if (startOfToday - t < 30 * 86400000) groups[2].items.push(s)
    else groups[3].items.push(s)
  }
  return groups.filter((g) => g.items.length > 0)
})

async function loadSessions() {
  try {
    const res = await agentSessionApi.listSessions()
    sessions.value = res.data.data || []
  } catch {
    // 请求拦截器已统一提示
  }
}

/** 切换会话：拉取历史并回放（含工具步骤） */
async function handleSwitchSession(s: AgentSessionInfo) {
  if (s.session_id === sessionId.value) return
  handleStop()
  sessionId.value = s.session_id
  messages.value = []
  try {
    const res = await agentSessionApi.getHistory(s.session_id)
    const turns = res.data.data || []
    messages.value = turns.map((t) => ({
      id: genId(),
      role: t.role,
      content: t.content || '',
      tools: (t.tools || []).map((step) => ({ name: step.name, state: step.state })),
    }))
  } catch {
    messages.value = []
  }
  scrollToBottom()
}

/** 删除会话（二次确认） */
async function handleDeleteSession(s: AgentSessionInfo) {
  try {
    await ElMessageBox.confirm(`确定删除会话「${s.title}」吗？删除后不可恢复。`, '删除会话', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  try {
    await agentSessionApi.deleteSession(s.session_id)
    sessions.value = sessions.value.filter((x) => x.session_id !== s.session_id)
    if (sessionId.value === s.session_id) handleNewSession()
  } catch {
    // 请求拦截器已统一提示
  }
}

onMounted(loadSessions)

function handleStop() {
  if (abortController) {
    abortController.abort()
    abortController = null
  }
  loading.value = false
  const last = messages.value[messages.value.length - 1]
  if (last && last.role === 'assistant') last.loading = false
}

async function handleSend() {
  const text = input.value.trim()
  if (!text || loading.value) return

  messages.value.push({ id: genId(), role: 'user', content: text, tools: [] })
  const bot: ChatMsg = { id: genId(), role: 'assistant', content: '', tools: [], loading: true }
  messages.value.push(bot)
  input.value = ''
  loading.value = true
  scrollToBottom()

  abortController = new AbortController()

  await streamChat(
    { message: text, session_id: sessionId.value || undefined },
    {
      signal: abortController.signal,
      onEvent: (ev: AgentStreamEvent) => applyEvent(bot, ev),
      onError: (msg: string) => {
        bot.loading = false
        bot.error = true
        bot.content = bot.content || msg
        loading.value = false
      },
      onComplete: () => {
        bot.loading = false
        if (!bot.content && bot.tools.length === 0) {
          bot.content = '（本轮无文本回复）'
        }
        loading.value = false
        abortController = null
        // 刷新侧边栏（标题/最后活跃时间变化，新会话首次出现）
        loadSessions()
      },
    }
  )
}

function applyEvent(bot: ChatMsg, ev: AgentStreamEvent) {
  switch (ev.type) {
    case 'session':
      if (!sessionId.value) {
        sessionId.value = ev.sessionId
        // 新会话首包：立即刷新侧边栏列表
        loadSessions()
      } else {
        sessionId.value = ev.sessionId
      }
      break
    case 'delta':
      bot.content += ev.content
      break
    case 'tool':
      bot.tools.push({ name: ev.name, state: 'running' })
      break
    case 'tool_result': {
      const step = [...bot.tools].reverse().find((t) => t.name === ev.name && t.state === 'running')
      if (step) {
        step.state = ev.state && ev.state.toUpperCase() === 'SUCCESS' ? 'success' : 'error'
      }
      break
    }
    case 'confirm':
      bot.tools.push(...(ev.tools || []).map((name) => ({ name, state: 'running' as const })))
      break
    case 'error':
      bot.error = true
      bot.content = bot.content ? `${bot.content}\n${ev.message}` : ev.message
      break
    case 'done':
      break
  }
  scrollToBottom()
}

onBeforeUnmount(() => {
  if (abortController) abortController.abort()
})
</script>

<style scoped lang="scss">
.agent-page {
  display: flex;
  gap: 12px;
  height: calc(100vh - 64px - 40px);
}

// ===== 左侧历史会话侧边栏 =====
.session-side {
  width: 240px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: #fff;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 4px rgba(0, 21, 41, 0.06);

  .side-head {
    padding: 12px;
    border-bottom: 1px solid #ebeef5;

    .new-chat-btn {
      width: 100%;
    }
  }

  .session-list {
    flex: 1;
    overflow-y: auto;
    padding: 8px;
  }

  .group-label {
    padding: 8px 8px 4px;
    font-size: 12px;
    color: #909399;
  }

  .session-item {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 8px 10px;
    border-radius: 6px;
    cursor: pointer;
    font-size: 13px;
    color: #606266;
    transition: background 0.2s;

    &:hover {
      background: #f2f3f5;
    }

    &.active {
      background: #ecf5ff;
      color: #409eff;
    }

    .session-title {
      flex: 1;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }

    .session-delete {
      display: none;
      flex-shrink: 0;
      color: #909399;

      &:hover {
        color: #f56c6c;
      }
    }

    &:hover .session-delete {
      display: inline-flex;
    }
  }

  .session-empty {
    padding: 28px 0;
    text-align: center;
    font-size: 12px;
    color: #c0c4cc;
  }
}

.agent-chat {
  flex: 1;
  display: flex;
  flex-direction: column;
  height: 100%;
  background: #fff;
  border-radius: 8px;
  overflow: hidden;
  box-shadow: 0 1px 4px rgba(0, 21, 41, 0.06);
}

.chat-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 20px;
  border-bottom: 1px solid #ebeef5;

  .chat-title {
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 16px;
    font-weight: 600;
    color: #303133;

    .session-tag {
      margin-left: 4px;
      font-weight: 400;
    }
  }
}

.chat-body {
  flex: 1;
  overflow-y: auto;
  padding: 20px;
  background: #f7f8fa;
}

.chat-empty {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;

  .empty-title {
    margin: 12px 0 0;
    font-size: 16px;
    color: #303133;
    font-weight: 500;
  }

  .empty-desc {
    margin: 0 0 16px;
    font-size: 13px;
    color: #909399;
  }

  .quick-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
    width: 420px;
    max-width: 90%;
  }

  .quick-item {
    padding: 10px 14px;
    background: #fff;
    border: 1px solid #e4e7ed;
    border-radius: 8px;
    font-size: 13px;
    color: #606266;
    cursor: pointer;
    transition: all 0.2s;

    &:hover {
      border-color: #409eff;
      color: #409eff;
      background: #f0f7ff;
    }
  }
}

.msg-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 18px;

  &.user {
    justify-content: flex-end;
  }

  .avatar {
    flex-shrink: 0;
  }

  .user-avatar {
    background: #409eff;
    color: #fff;
    font-size: 14px;
  }

  .bot-avatar {
    background: #ecf5ff;
    color: #409eff;
  }
}

.bot-col {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: 76%;
}

.bubble {
  padding: 10px 14px;
  border-radius: 10px;
  font-size: 14px;
  line-height: 1.7;
  word-break: break-word;
  white-space: pre-wrap;
}

.user-bubble {
  background: #409eff;
  color: #fff;
  border-top-right-radius: 2px;
  max-width: 70%;
}

.bot-bubble {
  background: #fff;
  color: #303133;
  border: 1px solid #ebeef5;
  border-top-left-radius: 2px;
  // Markdown 渲染后由标签自身控制换行，取消纯文本的 pre-wrap
  white-space: normal;

  &.error {
    border-color: #fde2e2;
    background: #fef0f0;
    color: #f56c6c;
  }

  // ===== Markdown 渲染样式 =====
  .bot-text {
    :deep(p) {
      margin: 4px 0;
    }

    :deep(h1), :deep(h2), :deep(h3), :deep(h4) {
      margin: 10px 0 6px;
      font-weight: 600;
      color: #303133;
      line-height: 1.4;
    }

    :deep(h1) { font-size: 18px; }
    :deep(h2) { font-size: 16px; }
    :deep(h3) { font-size: 15px; }
    :deep(h4) { font-size: 14px; }

    :deep(ul), :deep(ol) {
      margin: 4px 0;
      padding-left: 20px;
    }

    :deep(li) {
      margin: 2px 0;
    }

    :deep(strong) {
      font-weight: 600;
      color: #303133;
    }

    :deep(blockquote) {
      margin: 6px 0;
      padding: 4px 12px;
      border-left: 3px solid #dcdfe6;
      color: #909399;
      background: #f7f8fa;
      border-radius: 0 4px 4px 0;
    }

    :deep(code) {
      padding: 1px 5px;
      background: #f5f7fa;
      border: 1px solid #e4e7ed;
      border-radius: 4px;
      font-size: 12px;
      font-family: 'SFMono-Regular', Consolas, Menlo, monospace;
      color: #c7254e;
    }

    :deep(pre) {
      margin: 8px 0;
      padding: 10px 12px;
      background: #f5f7fa;
      border: 1px solid #e4e7ed;
      border-radius: 6px;
      overflow-x: auto;

      code {
        padding: 0;
        background: none;
        border: none;
        color: #303133;
      }
    }

    :deep(table) {
      display: block;
      margin: 8px 0;
      border-collapse: collapse;
      overflow-x: auto;
      font-size: 13px;
    }

    :deep(th), :deep(td) {
      padding: 6px 12px;
      border: 1px solid #dcdfe6;
      text-align: left;
    }

    :deep(th) {
      background: #f5f7fa;
      font-weight: 600;
      white-space: nowrap;
    }

    :deep(tr:nth-child(even) td) {
      background: #fafbfc;
    }

    :deep(hr) {
      margin: 10px 0;
      border: none;
      border-top: 1px solid #ebeef5;
    }

    :deep(a) {
      color: #409eff;
      text-decoration: none;

      &:hover {
        text-decoration: underline;
      }
    }

    // 首尾元素不留多余外边距
    :deep(> *:first-child) {
      margin-top: 0;
    }

    :deep(> *:last-child) {
      margin-bottom: 0;
    }
  }
}

.tool-steps {
  display: flex;
  flex-direction: column;
  gap: 4px;

  .tool-step {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: 12px;
    color: #909399;
    background: #fff;
    border: 1px solid #ebeef5;
    border-radius: 6px;
    padding: 4px 10px;
    width: fit-content;

    .tool-name {
      color: #606266;
    }

    .tool-state {
      color: #c0c4cc;
    }
  }
}

.typing {
  display: inline-flex;
  gap: 3px;
  margin-left: 6px;
  vertical-align: middle;

  i {
    width: 5px;
    height: 5px;
    border-radius: 50%;
    background: #c0c4cc;
    animation: blink 1.2s infinite ease-in-out;

    &:nth-child(2) { animation-delay: 0.2s; }
    &:nth-child(3) { animation-delay: 0.4s; }
  }
}

@keyframes blink {
  0%, 80%, 100% { opacity: 0.3; }
  40% { opacity: 1; }
}

.chat-footer {
  border-top: 1px solid #ebeef5;
  padding: 12px 20px 16px;

  .footer-actions {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-top: 10px;

    .tip {
      font-size: 12px;
      color: #c0c4cc;
    }
  }
}
</style>
