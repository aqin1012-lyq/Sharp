<template>
  <div class="mail-reader">
    <!-- 页头 -->
    <div class="page-head">
      <span class="eyebrow">Mailbox</span>
      <h1 class="display">邮件取件</h1>
      <p class="lede">
        读取 Outlook、Gmail 和 012e 的最新邮件，自动提取验证码。
        Gmail 可使用 Google 只读授权，也支持手动 OAuth 凭据和应用专用密码。
      </p>
    </div>

    <!-- 凭据 & 取件 -->
    <el-card shadow="never" class="section">
      <template #header>
        <div class="card-header">
          <div class="head-text">
            <span class="eyebrow"><span class="dot"></span>Credentials</span>
            <span class="head-title">凭据来源</span>
          </div>
        </div>
      </template>

      <el-form label-width="90px" class="entry-form">
        <el-form-item label="服务商">
          <el-radio-group v-model="provider" class="type-chips" :disabled="!!gmailAction" @change="onProviderChange">
            <el-radio-button value="outlook">Outlook</el-radio-button>
            <el-radio-button value="gmail">Gmail</el-radio-button>
            <el-radio-button value="012e">012e</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="provider === 'gmail'" label="认证方式">
          <el-radio-group v-model="gmailAuth" class="type-chips" :disabled="!!gmailAction">
            <el-radio-button value="password">应用专用密码</el-radio-button>
            <el-radio-button value="google">Google 授权</el-radio-button>
            <el-radio-button value="oauth">手动 OAuth</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="usesGoogle" label="授权状态">
          <div class="mail-connection">
            <div class="mail-connection-row">
              <template v-if="gmailConnection">
                <el-tag type="success" effect="plain">已连接</el-tag>
                <span class="mail-connection-email">{{ gmailConnection.email }}</span>
                <span class="mail-connection-detail">有效至 {{ fmtDate(gmailConnection.expiresAt) }}</span>
                <el-button
                  :loading="gmailAction === 'disconnect'"
                  :disabled="loading || !!gmailAction"
                  @click="handleGmailDisconnect"
                >断开连接</el-button>
              </template>
              <span v-else-if="gmailAction === 'complete'" role="status">正在完成 Google 授权…</span>
              <template v-else>
                <el-button type="primary" plain :loading="gmailAction === 'authorize'" @click="handleGmailAuthorize">
                  使用 Google 授权
                </el-button>
                <span class="mail-connection-detail">授予 Gmail 邮件读取权限</span>
              </template>
            </div>
            <span v-if="gmailError" class="mail-connection-error" role="alert">{{ gmailError }}</span>
          </div>
        </el-form-item>

        <el-form-item v-else label="来源">
          <el-radio-group v-model="source" class="type-chips">
            <el-radio-button value="paste">粘贴原始串</el-radio-button>
            <el-radio-button value="account">从已存账号</el-radio-button>
            <el-radio-button value="manual">手动填写</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <!-- 粘贴原始串 -->
        <template v-if="!usesGoogle && source === 'paste'">
          <el-form-item label="原始串">
            <div class="paste-block">
              <el-input
                v-model="rawStr"
                type="textarea"
                :rows="3"
                resize="vertical"
                class="raw-input"
                :placeholder="schema.placeholder"
              />
              <div class="schema-hint">
                <span v-html="schema.hint"></span>
                <el-button text size="small" @click="loadPasteExample">载入示例</el-button>
              </div>
              <div v-if="rawStr.trim()" class="parse-echo">
                <span class="echo-item"><i>邮箱</i>{{ parsed.email || '—' }}</span>
                <span v-for="k in credKeys" :key="k" class="echo-item">
                  <i>{{ credLabel[k] }}</i>{{ secretKeys.includes(k) ? mask(parsed[k]) : (parsed[k] || '—') }}
                </span>
              </div>
            </div>
          </el-form-item>
        </template>

        <!-- 从已存账号 -->
        <template v-else-if="!usesGoogle && source === 'account'">
          <el-form-item label="选择账号">
            <el-select
              v-model="accountId"
              filterable
              remote
              clearable
              reserve-keyword
              :placeholder="usesSavedGmail ? '按邮箱搜索已入库的 Gmail 账号' : `按邮箱 / 备用邮箱 / UUID 搜索已入库的 ${providerLabel} 账号`"
              :remote-method="searchAccounts"
              :loading="accLoading"
              style="width: 100%; max-width: 460px"
              @change="onAccountChange"
            >
              <el-option
                v-for="a in accountOptions"
                :key="a.id"
                :label="`#${a.id} · ${a.email}`"
                :value="a.id"
              />
            </el-select>
          </el-form-item>
          <el-form-item v-if="savedGmailSelection" label="取件状态">
            <div class="mail-connection">
              <div class="mail-connection-row">
                <span v-if="savedGmailSelection.action === 'check'" role="status">正在检查绑定…</span>
                <template v-else-if="savedGmailSelection.connected">
                  <el-tag type="success" effect="plain">已绑定</el-tag>
                  <el-button
                    :loading="savedGmailSelection.action === 'disconnect'"
                    :disabled="loading || !!savedGmailSelection.action"
                    @click="handleSavedGmailDisconnect"
                  >解除绑定并移除密码</el-button>
                </template>
                <template v-else>
                  <el-input
                    v-model="savedGmailAppPassword"
                    type="password"
                    autocomplete="new-password"
                    aria-label="Gmail 应用专用密码"
                    placeholder="输入 Gmail 应用专用密码"
                    class="gmail-app-password"
                    :disabled="!!savedGmailSelection.action"
                    @keydown.enter.prevent="handleSavedGmailVerify"
                  />
                  <el-button
                    type="primary"
                    plain
                    :loading="savedGmailSelection.action === 'verify'"
                    :disabled="!savedGmailAppPassword.trim() || !!savedGmailSelection.action"
                    @click="handleSavedGmailVerify"
                  >验证并保存</el-button>
                </template>
              </div>
              <div v-if="!savedGmailSelection.connected && savedGmailSelection.action !== 'check'" class="mail-connection-detail">
                验证成功后，Sharp 会在服务端加密保存应用专用密码，用于后续取件。
              </div>
              <span v-if="savedGmailSelection.error" class="mail-connection-error" role="alert">{{ savedGmailSelection.error }}</span>
            </div>
          </el-form-item>
          <el-form-item v-else-if="accountId && !usesSavedGmail" label="已选">
            <span class="parse-echo">
              <span class="echo-item"><i>邮箱</i>{{ parsed.email || '—' }}</span>
              <span v-for="k in credKeys" :key="k" class="echo-item">
                <i>{{ credLabel[k] }}</i>{{ secretKeys.includes(k) ? mask(parsed[k]) : (parsed[k] || '—') }}
              </span>
            </span>
          </el-form-item>
          <el-form-item v-if="accountId && provider === 'gmail' && gmailAuth === 'oauth' && !parsed.clientSecret" label="clientSecret">
            <el-input v-model="manual.clientSecret" placeholder="库中未存 clientSecret，请在此补充" style="max-width: 460px" />
          </el-form-item>
        </template>

        <!-- 手动填写 -->
        <template v-else-if="!usesGoogle">
          <el-form-item v-if="provider !== '012e'" label="邮箱">
            <el-input v-model="manual.email" :placeholder="provider === 'gmail' ? 'xxx@gmail.com' : 'xxx@outlook.com'" style="max-width: 460px" />
          </el-form-item>
          <el-form-item v-for="k in credKeys" :key="k" :label="credLabel[k]">
            <el-input
              v-model="manual[k]"
              :type="k === 'password' ? 'password' : 'text'"
              :autocomplete="k === 'password' ? 'new-password' : undefined"
              :placeholder="credPlaceholder[k]"
              style="max-width: 460px"
            />
          </el-form-item>
          <el-form-item v-if="usesManualGmailPassword">
            <span class="mail-connection-detail">
              取件成功后，Sharp 会在服务端加密保存应用专用密码。下次取件可通过「从已存账号」选择该邮箱。
            </span>
          </el-form-item>
        </template>

        <!-- 012e 无文件夹概念，隐藏文件夹/条数 -->
        <el-form-item v-if="provider !== '012e'" label="文件夹">
          <el-radio-group v-model="folder" class="type-chips">
            <el-radio-button value="all">全部</el-radio-button>
            <el-radio-button value="inbox">收件箱</el-radio-button>
            <el-radio-button value="junk">垃圾箱</el-radio-button>
          </el-radio-group>
          <span class="count-field">
            条数
            <el-input-number v-model="limit" :min="1" :max="30" size="small" controls-position="right" />
          </span>
        </el-form-item>
      </el-form>

      <div class="toolbar">
        <el-button type="primary" :loading="loading" :disabled="!canFetch" @click="handleFetch">
          {{ loading ? '取件中…' : usesManualGmailPassword ? '取件并保存' : '取件' }}
        </el-button>
        <el-button :disabled="loading" @click="clearAll">清空</el-button>
        <span v-if="disabledReason" class="disabled-reason">{{ disabledReason }}</span>
        <span class="spacer"></span>
        <span v-if="fetchedAt" class="fetched-at">上次取件：{{ fetchedAt }}</span>
      </div>
    </el-card>

    <!-- 结果 -->
    <el-card shadow="never" class="section">
      <template #header>
        <div class="card-header">
          <div class="head-text">
            <span class="eyebrow"><span class="dot good"></span>Inbox</span>
            <span class="head-title">取件结果</span>
          </div>
          <span class="result-count">{{ messages.length }} 封</span>
        </div>
      </template>

      <!-- 最新验证码高亮 -->
      <div v-if="latestCode" class="code-hero">
        <div class="code-hero-label">最新验证码</div>
        <div class="code-hero-val mono">{{ latestCode }}</div>
        <el-button size="small" @click="copyText(latestCode, '已复制验证码')">复制</el-button>
        <span class="code-hero-from">来自：{{ codeFrom }}</span>
      </div>

      <!-- 邮件列表 -->
      <div v-if="messages.length" class="mail-list">
        <div v-for="(m, i) in messages" :key="i" class="mail-item">
          <div class="mail-row" @click="toggle(i)">
            <el-icon class="chev" :class="{ open: expanded[i] }"><ArrowRight /></el-icon>
            <div class="mail-main">
              <div class="mail-top">
                <span class="mail-subject">{{ m.subject || '（无主题）' }}</span>
                <el-tag :type="m.folder === '垃圾箱' ? 'warning' : 'info'" size="small" effect="plain">
                  {{ m.folder }}
                </el-tag>
                <span
                  v-if="m.verifyCode"
                  class="code-badge mono"
                  title="点击复制验证码"
                  @click.stop="copyText(m.verifyCode, '已复制验证码')"
                >
                  {{ m.verifyCode }}
                  <el-icon><CopyDocument /></el-icon>
                </span>
              </div>
              <div class="mail-meta">
                <span class="mail-from">{{ m.fromName ? `${m.fromName} <${m.from}>` : (m.from || '未知发件人') }}</span>
                <span class="mail-date">{{ fmtDate(m.date) }}</span>
              </div>
              <div v-if="!expanded[i]" class="mail-preview">{{ m.preview || '（无正文）' }}</div>
            </div>
          </div>
          <div v-if="expanded[i]" class="mail-body">
            <!-- 信头明细：收件人 / 抄送 / 回复至 / 投递链路 -->
            <dl class="mail-headers">
              <template v-for="h in headerRows(m)" :key="h.k">
                <dt>{{ h.k }}</dt>
                <dd class="mono">
                  {{ h.v }}
                  <el-icon class="copy-h" title="复制" @click="copyText(h.v, `已复制${h.k}`)"><CopyDocument /></el-icon>
                </dd>
              </template>
            </dl>
            <div class="mail-body-tools">
              <el-radio-group
                v-if="m.bodyHtml"
                v-model="viewMode[i]"
                class="type-chips view-chips"
                size="small"
              >
                <el-radio-button value="html">原文</el-radio-button>
                <el-radio-button value="text">纯文本</el-radio-button>
              </el-radio-group>
              <el-button text size="small" @click="copyText(m.body, '已复制正文')">复制正文</el-button>
            </div>
            <iframe
              v-if="m.bodyHtml && viewMode[i] !== 'text'"
              class="mail-html"
              sandbox="allow-same-origin allow-popups allow-popups-to-escape-sandbox"
              :srcdoc="htmlDoc(m.bodyHtml)"
              @load="autoHeight"
            ></iframe>
            <pre v-else class="mail-body-text">{{ m.body || '（无正文）' }}</pre>
          </div>
        </div>
      </div>
      <div v-else class="empty-state">
        {{ loading ? `正在从 ${providerLabel} 拉取最新邮件…` : '取件后，最新邮件和提取的验证码会显示在这里。' }}
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { ElMessage } from 'element-plus'
import {
  authorizeGmail,
  completeGmailAuthorization,
  disconnectGmail,
  disconnectSavedGmailAccount,
  fetchMail,
  getSavedGmailConnection,
  listSavedGmailAccounts,
  verifySavedGmailConnection
} from '../api/mail'
import {
  getGmailConnectionKey,
  parseGmailConnection,
  readGmailConnection,
  takeGmailCallback,
  writeGmailConnection
} from '../api/gmailConnection'
import { listEmail } from '../api/email'

let gmailConnectionKey = getGmailConnectionKey()
let gmailCallback = takeGmailCallback(gmailConnectionKey)
const gmailConnection = ref(readGmailConnection(gmailConnectionKey))
const gmailAction = ref('')
const gmailError = ref('')
let gmailExpiryTimer

const provider = ref(gmailCallback || gmailConnection.value ? 'gmail' : 'outlook')
const gmailAuth = ref(provider.value === 'gmail' ? 'google' : 'password')
const usesGoogle = computed(() => provider.value === 'gmail' && gmailAuth.value === 'google')
const source = ref('account')
const usesGmailPassword = computed(() => provider.value === 'gmail' && gmailAuth.value === 'password')
const usesSavedGmail = computed(() => usesGmailPassword.value && source.value === 'account')
const usesManualGmailPassword = computed(() => usesGmailPassword.value && source.value === 'manual')
const folder = ref('all')
const limit = ref(10)
const loading = ref(false)
const messages = ref([])
const expanded = reactive({})
const viewMode = reactive({})          // 每封邮件的正文视图：html | text
const fetchedAt = ref('')

const providerLabel = computed(() => ({ gmail: 'Gmail', '012e': '012e' }[provider.value] || 'Outlook'))

async function handleGmailAuthorize() {
  if (gmailAction.value) return
  const key = getGmailConnectionKey()
  if (!key) return
  gmailError.value = ''
  gmailAction.value = 'authorize'
  try {
    const res = await authorizeGmail()
    if (key !== getGmailConnectionKey()) return
    if (!res.data?.authorizationUrl) throw new Error('未获取到 Google 授权地址')
    window.location.assign(res.data.authorizationUrl)
  } catch (error) {
    gmailError.value = error.message || '暂时无法发起 Google 授权，请重试。'
  } finally {
    gmailAction.value = ''
  }
}

async function handleGmailCallback({ error, code, state, connectionKey }) {
  if (error) {
    gmailError.value = error === 'access_denied' ? '已取消 Google 授权。' : 'Google 授权失败，请重试。'
    return
  }
  if (!code || !state) {
    gmailError.value = 'Google 授权返回信息不完整，请重新授权。'
    return
  }
  if (connectionKey !== getGmailConnectionKey()) return
  gmailAction.value = 'complete'
  try {
    const res = await completeGmailAuthorization({ code, state })
    if (connectionKey !== getGmailConnectionKey()) return
    const connection = parseGmailConnection(res.data)
    if (!connection) throw new Error('未获取到 Gmail 连接，请重新授权。')
    writeGmailConnection(connectionKey, connection)
    gmailConnection.value = connection
  } catch (failure) {
    gmailError.value = failure.message || '无法完成 Google 授权，请重试。'
  } finally {
    gmailAction.value = ''
  }
}

function forgetGmailConnection(message = '') {
  writeGmailConnection(gmailConnectionKey, null)
  gmailConnection.value = null
  gmailError.value = message
  if (usesGoogle.value) {
    clearMailResults()
    fetchedAt.value = ''
  }
}

async function handleGmailDisconnect() {
  if (!gmailConnection.value || gmailAction.value || loading.value) return
  const { connectionId } = gmailConnection.value
  gmailError.value = ''
  gmailAction.value = 'disconnect'
  try {
    await disconnectGmail(connectionId)
    if (gmailConnection.value?.connectionId === connectionId) forgetGmailConnection()
  } catch (error) {
    if (gmailConnection.value?.connectionId === connectionId) {
      if (error.code === 409) forgetGmailConnection(error.message)
      else gmailError.value = error.message || '无法断开 Gmail 连接，请重试。'
    }
  } finally {
    gmailAction.value = ''
  }
}

function syncGmailAuth() {
  const currentKey = getGmailConnectionKey()
  if (currentKey !== gmailConnectionKey) {
    forgetGmailConnection()
    gmailConnectionKey = currentKey
    if (usesSavedGmail.value) {
      resetAccountSelection()
      if (currentKey) searchAccounts()
    }
  }
}

watch(gmailConnection, (connection) => {
  clearTimeout(gmailExpiryTimer)
  if (!connection) return

  function checkExpiry() {
    const remaining = Date.parse(connection.expiresAt) - Date.now()
    if (remaining <= 0) {
      forgetGmailConnection('Google 授权已过期，请重新授权。')
      return
    }
    gmailExpiryTimer = setTimeout(checkExpiry, Math.min(remaining, 2_147_483_647))
  }
  checkExpiry()
}, { immediate: true })

onMounted(() => {
  window.addEventListener('storage', syncGmailAuth)
  const callback = gmailCallback
  gmailCallback = null
  if (callback) handleGmailCallback(callback)
})
onBeforeUnmount(() => {
  window.removeEventListener('storage', syncGmailAuth)
  clearTimeout(gmailExpiryTimer)
})

/* —— 各服务商/认证方式需要的凭据字段 —— */
const credLabel = { refreshToken: 'refreshToken', clientId: 'clientId', clientSecret: 'clientSecret', password: '应用专用密码', extraUrl: '取件链接' }
const credPlaceholder = computed(() => ({
  refreshToken: provider.value === 'gmail' ? '1//0g...' : 'M.C5...',
  clientId: '9e5f94bc-...',
  clientSecret: 'GOCSPX-...',
  password: '16 位应用专用密码（非登录密码）',
  extraUrl: 'http://mail.012e.com/api/getcode.php?token=...'
}))
const secretKeys = ['refreshToken', 'clientSecret', 'password']
const credKeys = computed(() => {
  if (provider.value === '012e') return ['extraUrl']
  if (provider.value === 'outlook') return ['refreshToken', 'clientId']
  if (gmailAuth.value === 'password') return ['password']
  return ['refreshToken', 'clientId', 'clientSecret']
})

/* —— 粘贴原始串：不同服务商/方式的拆分模板 —— */
const PASTE_SCHEMAS = {
  outlook: {
    placeholder: '邮箱----密码----refreshToken----clientId----说明----cookie----值',
    hint: '按 “----” 拆分：第 1 段为<b>邮箱</b>、第 3 段为 <b>refreshToken</b>、第 4 段为 <b>clientId</b>（与邮箱管理里 Outlook 模板一致）。',
    map: (s) => ({ email: s[0], refreshToken: s[2], clientId: s[3] }),
    example: [
      'TimothyFuller1177@outlook.com', 'levdsh925786',
      'M.C525_SN1.0.U.MsaArtifacts-ChhjhmrdVl8aj7fSiHaDYME',
      '9e5f94bc-e8a4-4e73-b8be-63364c29d753',
      '请复制前面所有数据到 2fa.run/mail 粘贴', 'cookie', 'sk-ant-sid02-abc123'
    ]
  },
  'gmail-oauth': {
    placeholder: '邮箱----clientId----clientSecret----refreshToken',
    hint: '按 “----” 拆分：第 1 段为<b>邮箱</b>、第 2 段为 <b>clientId</b>、第 3 段为 <b>clientSecret</b>、第 4 段为 <b>refreshToken</b>。',
    map: (s) => ({ email: s[0], clientId: s[1], clientSecret: s[2], refreshToken: s[3] }),
    example: [
      'someone@gmail.com',
      '1234567890-abcdefg.apps.googleusercontent.com',
      'GOCSPX-xxxxxxxxxxxxxxxxxxxx',
      '1//0gABCDEF-refresh-token-example'
    ]
  },
  'gmail-password': {
    placeholder: '邮箱----应用专用密码',
    hint: '按 “----” 拆分：第 1 段为<b>邮箱</b>、第 2 段为 <b>应用专用密码</b>（16 位，非登录密码）。',
    map: (s) => ({ email: s[0], password: s[1] }),
    example: ['someone@gmail.com', 'abcd efgh ijkl mnop']
  },
  '012e': {
    placeholder: '取件链接（http://mail.012e.com/api/getcode.php?token=...），或 邮箱----密码----取件链接',
    hint: '直接粘<b>取件链接</b>即可；也兼容 <b>邮箱----密码----取件链接</b>（自动取其中的链接）。',
    map: (s) => ({ email: s[0], extraUrl: s.find((x) => /^https?:\/\//i.test(x)) || s[s.length - 1] }),
    example: ['2w4vsfe430@012e.com', '0m87', 'http://mail.012e.com/api/getcode.php?token=Mnc0djNz']
  }
}
const schemaKey = computed(() => {
  if (provider.value === 'outlook') return 'outlook'
  if (provider.value === '012e') return '012e'
  return `gmail-${gmailAuth.value}`
})
const schema = computed(() => PASTE_SCHEMAS[schemaKey.value])

const rawStr = ref('')
function loadPasteExample() {
  rawStr.value = schema.value.example.join('----')
}

/* —— 从已存账号 —— */
const accountId = ref(null)
const accountOptions = ref([])
const accLoading = ref(false)
const selectedAccount = ref(null)
const savedGmailSelection = ref(null)
const savedGmailAppPassword = ref('')
let accountSearchRevision = 0
let accountSearchKeyword

async function searchAccounts(keyword) {
  const revision = ++accountSearchRevision
  const searchSavedGmail = usesSavedGmail.value
  accountSearchKeyword = keyword
  accLoading.value = true
  try {
    const res = searchSavedGmail
      ? await listSavedGmailAccounts(keyword)
      : await listEmail({ emailType: provider.value, keyword: keyword || undefined, page: 1, size: 20 })
    if (revision === accountSearchRevision) {
      accountOptions.value = searchSavedGmail ? res.data || [] : res.data.records || []
    }
  } catch {
    if (revision === accountSearchRevision) accountOptions.value = []
  } finally {
    if (revision === accountSearchRevision) accLoading.value = false
  }
}
function onAccountChange(id) {
  selectedAccount.value = accountOptions.value.find((a) => a.id === id) || null
}

function isCurrentSavedGmailSelection(selection) {
  return usesSavedGmail.value && savedGmailSelection.value === selection && accountId.value === selection.accountId &&
    getGmailConnectionKey() === gmailConnectionKey
}

async function updateSavedGmailConnection(action, request) {
  const selection = savedGmailSelection.value
  if (!selection || selection.action || !isCurrentSavedGmailSelection(selection)) return
  selection.action = action
  selection.error = ''
  try {
    const res = await request(selection.accountId)
    if (!isCurrentSavedGmailSelection(selection)) return
    selection.connected = res?.data?.connected === true
    if (action === 'disconnect') {
      clearMailResults()
      fetchedAt.value = ''
    }
  } catch (error) {
    if (isCurrentSavedGmailSelection(selection)) {
      if (error.code === 409) selection.connected = false
      selection.error = error.message || 'Gmail 绑定操作失败，请重试。'
    }
  } finally {
    if (isCurrentSavedGmailSelection(selection)) selection.action = ''
  }
}

function handleSavedGmailVerify() {
  const password = savedGmailAppPassword.value.replace(/\s/g, '')
  if (!password || savedGmailSelection.value?.action) return
  savedGmailAppPassword.value = ''
  updateSavedGmailConnection('verify', (id) => verifySavedGmailConnection(id, password))
}

function handleSavedGmailDisconnect() {
  updateSavedGmailConnection('disconnect', disconnectSavedGmailAccount)
}

watch([usesSavedGmail, accountId], ([enabled, id]) => {
  if (enabled || savedGmailSelection.value) {
    clearMailResults()
    fetchedAt.value = ''
  }
  savedGmailAppPassword.value = ''
  savedGmailSelection.value = enabled && id ? { accountId: id, connected: false, action: '', error: '' } : null
  if (savedGmailSelection.value) updateSavedGmailConnection('check', getSavedGmailConnection)
})

/* —— 手动填写（含所有可能字段） —— */
const manual = reactive({ email: '', refreshToken: '', clientId: '', clientSecret: '', password: '', extraUrl: '' })

/* 切换服务商时重置账号选择与列表，避免跨服务商串号 */
function onProviderChange() {
  if (provider.value === 'gmail') {
    gmailAuth.value = 'password'
    source.value = 'account'
  }
}
function resetAccountSelection() {
  accountSearchRevision++
  accountSearchKeyword = undefined
  accLoading.value = false
  accountId.value = null
  selectedAccount.value = null
  accountOptions.value = []
}
watch([provider, gmailAuth, usesSavedGmail], () => {
  resetAccountSelection()
  if (usesSavedGmail.value) searchAccounts()
}, { immediate: true })

/* —— 粘贴串按内容特征识别字段（不依赖字段顺序，容忍夹带说明段） —— */
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
const GUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
// 这批 2fa Outlook 账号通用的公共 clientId；串里没带 GUID 时回退到它（与后端默认一致）
const DEFAULT_OUTLOOK_CLIENT_ID = '9e5f94bc-e8a4-4e73-b8be-63364c29d753'
function detectFromSegments(segs) {
  const findBy = (fn) => segs.find(fn) || ''
  const email = findBy((s) => EMAIL_RE.test(s))
  if (provider.value === '012e') {
    return { email, extraUrl: findBy((s) => /^https?:\/\//i.test(s)) }
  }
  if (provider.value === 'outlook') {
    return {
      email,
      clientId: findBy((s) => GUID_RE.test(s)) || DEFAULT_OUTLOOK_CLIENT_ID,   // 无 GUID 则用默认公共 client
      refreshToken: findBy((s) => /^M\.[A-Za-z0-9._-]{20,}$/.test(s))         // Outlook refreshToken 以 M. 开头
    }
  }
  if (gmailAuth.value === 'oauth') {
    return {
      email,
      clientId: findBy((s) => /\.apps\.googleusercontent\.com$/i.test(s)),  // Google clientId
      clientSecret: findBy((s) => /^GOCSPX-/.test(s)),                       // Google clientSecret
      refreshToken: findBy((s) => /^1\/\//.test(s))                         // Google refreshToken 以 1// 开头
    }
  }
  // gmail 应用专用密码：邮箱之外、去空格后 ≥12 位的段视为 app password
  return {
    email,
    password: findBy((s) => s !== email && s.replace(/\s/g, '').length >= 12)
  }
}

/* —— 归一化出当前凭据 —— */
const parsed = computed(() => {
  if (usesGoogle.value || usesSavedGmail.value) return {}
  let base = {}
  if (source.value === 'paste') {
    const segs = rawStr.value.trim().split(/-{3,}/).map((x) => x.trim()).filter(Boolean)
    const positional = schema.value.map(segs)     // 按模板位置
    const detected = detectFromSegments(segs)     // 按内容特征
    // 特征识别优先，缺失再退回位置解析
    base = { ...positional }
    for (const k of Object.keys(detected)) if (detected[k]) base[k] = detected[k]
  } else if (source.value === 'account') {
    const a = selectedAccount.value
    base = {
      email: a?.email,
      refreshToken: a?.refreshToken,
      clientId: a?.clientId,
      clientSecret: manual.clientSecret,   // 库中暂无该列，从补充框取
      password: a?.password,
      extraUrl: a?.extraUrl
    }
  } else {
    base = { ...manual }
  }
  const out = { email: (base.email || '').trim() }
  for (const k of credKeys.value) out[k] = (base[k] || '').trim()
  return out
})

const canFetch = computed(() => {
  if (usesGoogle.value) return !!gmailConnection.value && !gmailAction.value
  if (usesSavedGmail.value) {
    const selection = savedGmailSelection.value
    return !!selection?.connected && selection.accountId === accountId.value && !selection.action
  }
  if (source.value === 'account') {
    if (!accountId.value) return false
    // gmail oauth 需要 clientSecret（库中无则用补充框）
    if (provider.value === 'gmail' && gmailAuth.value === 'oauth') return !!parsed.value.clientSecret
    return true
  }
  const p = parsed.value
  if (provider.value !== '012e' && !p.email) return false   // 012e 只需取件链接，无需邮箱
  return credKeys.value.every((k) => !!p[k])
})

/* 取件按钮为何不可点 —— 让缺失项对用户可见 */
const disabledReason = computed(() => {
  if (canFetch.value) return ''
  if (usesGoogle.value) return gmailAction.value || gmailError.value ? '' : '请先完成 Google 授权'
  if (usesSavedGmail.value && accountId.value) {
    return savedGmailSelection.value?.action || savedGmailSelection.value?.error ? '' : '请先验证 Gmail 应用专用密码'
  }
  if (source.value === 'account') {
    if (!accountId.value) return '请先选择账号'
    if (provider.value === 'gmail' && gmailAuth.value === 'oauth' && !parsed.value.clientSecret) {
      return '该账号未存 clientSecret，请在上方补充'
    }
    return ''
  }
  const p = parsed.value
  const missing = []
  if (provider.value !== '012e' && !p.email) missing.push('邮箱')
  for (const k of credKeys.value) if (!p[k]) missing.push(credLabel[k])
  return missing.length ? `请填写：${missing.join('、')}` : ''
})

const latestCode = computed(() => messages.value.find((m) => m.verifyCode)?.verifyCode || '')
const codeFrom = computed(() => {
  const m = messages.value.find((x) => x.verifyCode)
  return m ? (m.fromName || m.from || '未知') : ''
})

function mask(v) {
  if (!v) return '—'
  if (v.length <= 8) return v[0] + '••••'
  return v.slice(0, 4) + '••••' + v.slice(-4)
}

async function handleFetch() {
  if (loading.value || !canFetch.value) return
  if (usesGoogle.value || usesSavedGmail.value) {
    syncGmailAuth()
    if (!canFetch.value) return
  }
  const saveGmailAccount = usesManualGmailPassword.value
  const saveAuthKey = saveGmailAccount ? getGmailConnectionKey() : ''
  if (saveGmailAccount && !saveAuthKey) return
  const savedSelection = usesSavedGmail.value ? savedGmailSelection.value : null
  const connection = usesGoogle.value ? gmailConnection.value : null
  if (connection && Date.parse(connection.expiresAt) <= Date.now()) {
    forgetGmailConnection('Google 授权已过期，请重新授权。')
    return
  }
  loading.value = true
  clearMailResults()
  try {
    const payload = { provider: provider.value, folder: folder.value, limit: limit.value }
    if (provider.value === 'gmail') payload.authMode = gmailAuth.value
    if (connection) {
      payload.connectionId = connection.connectionId
    } else if (source.value === 'account') {
      payload.accountId = accountId.value
      // 账号缺 clientSecret 时用补充框
      if (provider.value === 'gmail' && gmailAuth.value === 'oauth') payload.clientSecret = parsed.value.clientSecret
    } else {
      Object.assign(payload, parsed.value)
    }
    if (saveGmailAccount) payload.saveGmailAccount = true
    const res = await fetchMail(payload)
    if (saveGmailAccount && saveAuthKey !== getGmailConnectionKey()) return
    if (savedSelection && !isCurrentSavedGmailSelection(savedSelection)) return
    if (connection && (!usesGoogle.value || gmailConnection.value?.connectionId !== connection.connectionId ||
        getGmailConnectionKey() !== gmailConnectionKey)) return
    messages.value = res.data || []
    if (saveGmailAccount) {
      if (manual.email.trim() === payload.email && manual.password.trim() === payload.password) manual.password = ''
      if (usesSavedGmail.value) searchAccounts(accountSearchKeyword)
      const count = messages.value.length
      ElMessage.success(count ? `Gmail 账号已保存，取到 ${count} 封邮件` : 'Gmail 账号已保存，该文件夹暂无邮件')
    } else if (!messages.value.length) {
      ElMessage.info('该文件夹暂无邮件')
    } else {
      ElMessage.success(`取到 ${messages.value.length} 封邮件`)
    }
    fetchedAt.value = new Date().toLocaleTimeString()
  } catch (error) {
    if (savedSelection && error.code === 409 && isCurrentSavedGmailSelection(savedSelection)) {
      savedSelection.connected = false
      savedSelection.error = error.message || 'Gmail 应用专用密码已失效，请重新验证并保存。'
    }
    if (connection && error.code === 409 && gmailConnection.value?.connectionId === connection.connectionId) {
      forgetGmailConnection(error.message || 'Google 授权已失效，请重新授权。')
    }
  } finally {
    loading.value = false
  }
}

function toggle(i) {
  expanded[i] = !expanded[i]
  // 有 HTML 正文的默认看原文
  if (expanded[i] && !viewMode[i]) viewMode[i] = 'html'
}

/** 展开后要显示的信头行，空字段不占位。 */
function headerRows(m) {
  const rows = [
    ['发件人', m.fromName ? `${m.fromName} <${m.from}>` : m.from],
    ['收件人', m.to],
    ['抄送', m.cc],
    ['回复至', m.replyTo],
    ['投递链路', m.forwardedTo],
    ['文件夹', m.folder]
  ]
  return rows.filter(([, v]) => !!v).map(([k, v]) => ({ k, v }))
}

/**
 * 把邮件 HTML 包成一份最小文档喂给 iframe：
 * 链接新窗口打开、禁脚本、图片不撑破容器；深浅主题下统一白底黑字，保证可读。
 */
function htmlDoc(bodyHtml) {
  return `<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="script-src 'none'">
<base target="_blank">
<style>
  html,body{margin:0;padding:0;background:#fff;color:#1f2328;}
  body{font:14px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif;padding:12px;word-break:break-word;}
  img{max-width:100%;height:auto;}
  img[src^="cid:"]{display:none;}   /* 内联附件图未随正文取回，藏掉裂图 */
  table{max-width:100%;}
  a{color:#2563eb;}
</style></head><body>${bodyHtml}</body></html>`
}

/** iframe 无法自适应高度，按内容实测（无 allow-scripts，邮件脚本不会执行）。图片加载完再量一次。 */
function autoHeight(e) {
  const el = e.target
  const measure = () => {
    try {
      const h = el.contentDocument?.documentElement?.scrollHeight
      el.style.height = h ? `${Math.min(h + 16, 640)}px` : '420px'
    } catch {
      el.style.height = '420px'
    }
  }
  measure()
  setTimeout(measure, 600)
}

function clearMailResults() {
  messages.value = []
  for (const k of Object.keys(expanded)) delete expanded[k]
  for (const k of Object.keys(viewMode)) delete viewMode[k]
}

function clearAll() {
  rawStr.value = ''
  savedGmailAppPassword.value = ''
  accountId.value = null
  selectedAccount.value = null
  manual.email = ''
  manual.refreshToken = ''
  manual.clientId = ''
  manual.clientSecret = ''
  manual.password = ''
  manual.extraUrl = ''
  clearMailResults()
  fetchedAt.value = ''
}

function fmtDate(iso) {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return d.toLocaleString()
}

async function copyText(text, msg) {
  if (!text) { ElMessage.warning('无可复制内容'); return }
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(msg || '已复制')
  } catch {
    ElMessage.error('复制失败，请手动选中复制')
  }
}
</script>

<style scoped>
.page-head { margin-bottom: 18px; }
.page-head .eyebrow { display: block; margin-bottom: 6px; }
.page-head h1 { font-size: clamp(24px, 4vw, 32px); margin: 0; color: var(--ink); }
.lede { color: var(--muted); margin: 8px 0 0; max-width: 68ch; line-height: 1.6; }

.section { margin-bottom: 20px; }
.card-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.head-text { display: flex; flex-direction: column; gap: 2px; }
.head-text .eyebrow { display: flex; align-items: center; gap: 7px; }
.head-title { font-weight: 600; font-size: 15px; color: var(--ink); }
.dot { width: 8px; height: 8px; border-radius: 50%; background: var(--accent); display: inline-block; }
.dot.good { background: var(--good); }
.result-count {
  font-family: var(--mono);
  font-size: 12px;
  color: var(--faint);
  font-variant-numeric: tabular-nums;
}

/* 来源 / 文件夹 chip 风格（与邮箱管理一致） */
.type-chips :deep(.el-radio-button__inner) {
  border-radius: 8px !important;
  border: 1px solid var(--border-strong);
  font-family: var(--mono);
  font-size: 12.5px;
  margin-right: 8px;
  box-shadow: none !important;
  background: var(--surface-2);
  color: var(--muted);
}
.type-chips :deep(.el-radio-button:first-child .el-radio-button__inner) { border-left: 1px solid var(--border-strong); }
.type-chips :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner) {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: var(--accent);
}

.mail-connection { width: 100%; }
.mail-connection-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 12px; }
.mail-connection-email { overflow-wrap: anywhere; }
.mail-connection-detail { color: var(--muted); font-size: 12px; }
.mail-connection-error { display: block; color: var(--el-color-danger); font-size: 12px; line-height: 1.5; margin-top: 6px; }
.gmail-app-password { width: min(100%, 250px); }

.paste-block { width: 100%; }
.raw-input :deep(.el-textarea__inner) {
  font-family: var(--mono);
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--ink);
}
.schema-hint {
  font-size: 12px;
  color: var(--faint);
  line-height: 1.6;
  margin-top: 6px;
}
.schema-hint b { color: var(--accent); font-weight: 600; }

.parse-echo {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  margin-top: 8px;
}
.echo-item {
  font-family: var(--mono);
  font-size: 12px;
  color: var(--ink);
  word-break: break-all;
}
.echo-item i {
  font-style: normal;
  color: var(--faint);
  margin-right: 6px;
}

.count-field {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-left: 8px;
  font-size: 12.5px;
  color: var(--muted);
}

.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 8px;
}
.toolbar .spacer { flex: 1 1 auto; }
.disabled-reason {
  font-size: 12px;
  color: var(--warn, #b8860b);
}
.fetched-at {
  font-family: var(--mono);
  font-size: 11.5px;
  color: var(--faint);
}

/* 最新验证码高亮 */
.code-hero {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  background: var(--accent-soft);
  border: 1px solid var(--accent);
  border-radius: 12px;
  padding: 14px 18px;
  margin-bottom: 16px;
}
.code-hero-label {
  font-family: var(--mono);
  font-size: 11px;
  letter-spacing: .12em;
  text-transform: uppercase;
  color: var(--accent);
}
.code-hero-val {
  font-size: 30px;
  font-weight: 600;
  letter-spacing: .12em;
  color: var(--accent-ink);
  font-variant-numeric: tabular-nums;
  line-height: 1;
}
.code-hero-from {
  font-size: 12px;
  color: var(--muted);
  margin-left: auto;
}

/* 邮件列表 */
.mail-list {
  border: 1px solid var(--border);
  border-radius: 12px;
  overflow: hidden;
}
.mail-item { border-bottom: 1px solid var(--border); }
.mail-item:last-child { border-bottom: 0; }
.mail-row {
  display: flex;
  gap: 10px;
  padding: 13px 16px;
  cursor: pointer;
  transition: background .12s ease;
}
.mail-row:hover { background: var(--surface-2); }
.chev {
  flex: none;
  margin-top: 3px;
  color: var(--faint);
  transition: transform .15s ease;
}
.chev.open { transform: rotate(90deg); }
.mail-main { min-width: 0; flex: 1; }
.mail-top {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.mail-subject {
  font-weight: 600;
  font-size: 13.5px;
  color: var(--ink);
}
.code-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 13px;
  font-weight: 600;
  letter-spacing: .06em;
  color: var(--good);
  background: var(--good-soft);
  border-radius: 7px;
  padding: 2px 8px;
  cursor: pointer;
}
.mail-meta {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 4px;
  font-size: 12px;
  color: var(--muted);
}
.mail-from { font-family: var(--mono); word-break: break-all; }
.mail-date { color: var(--faint); white-space: nowrap; }
.mail-preview {
  margin-top: 6px;
  font-size: 12.5px;
  color: var(--faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.mail-body {
  border-top: 1px dashed var(--border);
  background: var(--surface-2);
  padding: 12px 16px 16px;
}
.mail-body-tools {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
/* 信头明细：左标签右值，值可换行 */
.mail-headers {
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 4px 14px;
  margin: 0 0 12px;
  padding: 0 0 10px;
  border-bottom: 1px dashed var(--border);
  font-size: 12.5px;
}
.mail-headers dt {
  color: var(--faint);
  white-space: nowrap;
}
.mail-headers dd {
  margin: 0;
  color: var(--ink);
  word-break: break-all;
  font-size: 12px;
}
.copy-h {
  cursor: pointer;
  color: var(--faint);
  opacity: 0;
  transition: opacity .12s ease;
  vertical-align: -2px;
}
.mail-headers dd:hover .copy-h { opacity: 1; }
.view-chips :deep(.el-radio-button__inner) { margin-right: 6px; padding: 4px 12px; }
/* 邮件原文：沙箱 iframe，固定白底避免深色主题下邮件自带的深色文字不可读 */
.mail-html {
  display: block;
  width: 100%;
  height: 420px;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: #fff;
}
.mail-body-text {
  margin: 0;
  font-family: var(--mono);
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--ink);
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 420px;
  overflow: auto;
}

.empty-state {
  color: var(--faint);
  font-size: 13px;
  text-align: center;
  padding: 36px 0;
}

@media (max-width: 720px) {
  .code-hero-from { margin-left: 0; width: 100%; }
}
</style>
