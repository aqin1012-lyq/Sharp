<template>
  <div class="proxy-quality">
    <el-card shadow="never" class="check-card">
      <el-form label-position="top" @submit.prevent="runCheck">
        <el-form-item label="检测方式">
          <el-radio-group v-model="mode" :disabled="loading" aria-label="检测方式">
            <el-radio-button value="proxy">检测代理</el-radio-button>
            <el-radio-button value="ip">查询公网 IP</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="mode === 'proxy'" label="代理地址">
          <el-input
            v-model="proxyInput"
            type="password"
            show-password
            autocomplete="new-password"
            autocapitalize="none"
            spellcheck="false"
            placeholder="http://账号:密码@IP:端口"
            aria-describedby="proxy-format-hint"
            class="mono-input"
            :disabled="loading"
            @paste="rejectMultipleLines($event, $event.clipboardData)"
            @drop="rejectMultipleLines($event, $event.dataTransfer)"
          />
          <p id="proxy-format-hint" class="help">也可粘贴「IP:端口:账号:密码」。支持 HTTP、HTTPS 和 SOCKS，省略协议时按 HTTP 检测。</p>
        </el-form-item>
        <el-form-item v-else label="公网 IP 地址">
          <el-input
            v-model="ipInput"
            autocomplete="off"
            autocapitalize="none"
            spellcheck="false"
            placeholder="IPv4 或 IPv6 地址"
            aria-describedby="ip-lookup-hint"
            class="mono-input"
            :disabled="loading"
          />
          <p id="ip-lookup-hint" class="help">查询 IP 归属与风险标签。实测出口 IP 和耗时请使用「检测代理」。</p>
        </el-form-item>

        <div class="check-actions">
          <el-button type="primary" native-type="submit" :loading="loading" :disabled="!currentInput.trim()">
            {{ mode === 'proxy' ? '开始检测' : '查询 IP' }}
          </el-button>
          <el-button :disabled="loading || !currentInput" @click="clear">清空</el-button>
          <span v-if="loading" class="help" role="status">
            {{ mode === 'proxy' ? '正在检测连接并查询出口 IP…' : '正在查询 IP 归属…' }}
          </span>
        </div>
        <p v-if="error" class="check-error" role="alert">{{ error }}</p>
      </el-form>
    </el-card>

    <el-card v-if="result" shadow="never" aria-labelledby="quality-result-title">
      <template #header>
        <div class="result-heading">
          <h2 id="quality-result-title">{{ mode === 'proxy' ? '检测结果' : 'IP 查询结果' }}</h2>
          <el-tag v-if="mode === 'proxy'" type="success" effect="light">代理连接成功</el-tag>
        </div>
      </template>

      <dl class="overview" aria-live="polite">
        <div class="metric">
          <dt>{{ mode === 'proxy' ? '出口 IP' : '查询 IP' }}</dt>
          <dd class="mono">{{ result.ip }}</dd>
        </div>
        <div v-if="mode === 'proxy'" class="metric">
          <dt>请求耗时</dt>
          <dd class="mono">{{ latency }}</dd>
        </div>
        <div class="metric">
          <dt>IP 归属地</dt>
          <dd>{{ location }}</dd>
        </div>
      </dl>

      <el-alert v-if="result.profileError" :title="result.profileError" type="warning" :closable="false" show-icon />
      <div class="result-details">
        <section aria-labelledby="network-title">
          <h3 id="network-title">网络信息</h3>
          <dl>
            <div class="detail-line"><dt>ASN</dt><dd class="mono">{{ asn }}</dd></div>
            <div class="detail-line"><dt>组织 / 运营商</dt><dd>{{ result.organization || '未知' }}</dd></div>
            <div class="detail-line"><dt>网络类型</dt><dd>{{ networkType }}</dd></div>
          </dl>
        </section>

        <section aria-labelledby="signals-title">
          <h3 id="signals-title">风险与网络标签</h3>
          <dl class="signals">
            <div v-if="Number.isInteger(result.riskScore)" class="detail-line risk-score">
              <dt>{{ result.source }} 风险分</dt>
              <dd class="mono">{{ result.riskScore }}</dd>
            </div>
            <div v-for="signal in signals" :key="signal.key" class="detail-line">
              <dt>{{ signal.label }}</dt>
              <dd>
                <el-tag size="small" effect="plain" :type="signalTone(result[signal.key], signal.type)">
                  {{ signalLabel(result[signal.key]) }}
                </el-tag>
              </dd>
            </div>
          </dl>
        </section>
      </div>
      <div v-if="result.source || checkedTime" class="result-meta">
        <span v-if="result.source">数据来源 {{ result.source }}</span>
        <time v-if="checkedTime" :datetime="result.checkedAt">检测时间 {{ checkedTime }}</time>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { checkProxyQuality } from '../api/proxyQuality'
import { parseProxy } from '../utils/proxyFormat'

const signals = [
  { key: 'proxy', label: '代理', type: 'warning' },
  { key: 'vpn', label: 'VPN', type: 'warning' },
  { key: 'tor', label: 'Tor', type: 'warning' },
  { key: 'datacenter', label: '数据中心', type: 'info' },
  { key: 'mobile', label: '移动网络', type: 'info' }
]
const networkLabels = new Map([
  ['hosting', '机房 / 托管'],
  ['datacenter', '数据中心'],
  ['isp', '互联网服务提供商'],
  ['business', '企业网络'],
  ['education', '教育机构'],
  ['government', '政府机构'],
  ['mobile', '移动网络'],
  ['residential', '住宅网络'],
  ['unknown', '未知']
])

const mode = ref('proxy')
const proxyInput = ref('')
const ipInput = ref('')
const loading = ref(false)
const error = ref('')
const result = ref(null)
const currentInput = computed(() => mode.value === 'proxy' ? proxyInput.value : ipInput.value)

const location = computed(() => {
  const { country, region, city } = result.value ?? {}
  const parts = [...new Set([country, region, city].filter(Boolean))]
  return parts.join(' · ') || '未知'
})

const latency = computed(() => {
  const milliseconds = result.value?.latencyMs
  return Number.isFinite(milliseconds) && milliseconds >= 0 ? `${milliseconds} ms` : '未知'
})

const asn = computed(() => {
  const value = result.value?.asn
  if (value === undefined || value === null || value === '') return '未知'
  return /^\d+$/.test(value) ? `AS${value}` : value
})

const networkType = computed(() => {
  const value = result.value?.networkType
  if (typeof value !== 'string' || !value.trim()) return '未知'
  return networkLabels.get(value.toLowerCase()) || value
})

const checkedTime = computed(() => {
  if (!result.value?.checkedAt) return ''
  const date = new Date(result.value.checkedAt)
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleString('zh-CN', { hour12: false })
})

watch([mode, currentInput], () => {
  error.value = ''
  result.value = null
})

function signalLabel(value) {
  if (value === true) return '是'
  if (value === false) return '否'
  return '未知'
}

function signalTone(value, positiveTone) {
  if (value === true) return positiveTone
  if (value === false) return 'success'
  return 'info'
}

function clear() {
  if (mode.value === 'proxy') proxyInput.value = ''
  else ipInput.value = ''
}

function rejectMultipleLines(event, transfer) {
  if (!/[\r\n]/.test(transfer?.getData('text/plain').trim())) return
  event.preventDefault()
  result.value = null
  error.value = '每次检测请输入一条代理地址。'
}

async function runCheck() {
  const input = currentInput.value.trim()
  if (!input || loading.value) return
  error.value = ''
  result.value = null

  let payload
  try {
    payload = mode.value === 'proxy' ? parseProxy(input) : { host: input }
  } catch (cause) {
    error.value = cause.message || '请检查代理地址格式。'
    return
  }

  loading.value = true
  try {
    const { data } = await checkProxyQuality(payload)
    if (data?.error || !data?.ip) {
      error.value = data?.error || '检测服务未返回 IP，请重试。'
      return
    }
    result.value = data
  } catch (cause) {
    error.value = cause.response?.data?.message || cause.message || '检测失败，请重试。'
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.proxy-quality { display: grid; gap: 18px; max-width: 1000px; }
.check-card .el-form-item { max-width: 670px; margin-bottom: 16px; }
.mono-input :deep(.el-input__inner) { font-family: var(--mono); }
.check-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.check-actions .el-button + .el-button { margin-left: 0; }
.help { margin: 4px 0 0; color: var(--muted); font-size: 13px; line-height: 1.5; }
.check-actions .help { margin: 0; }
.check-error { margin: 12px 0 0; color: var(--bad); line-height: 1.5; }
.result-heading { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.result-heading h2 { margin: 0; color: var(--ink); font-size: 16px; }
.overview { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 175px), 1fr)); gap: 12px; margin: 0 0 18px; }
.metric { min-width: 0; padding: 14px; border: 1px solid var(--border); border-radius: 10px; background: var(--surface-2); }
.metric dd { margin: 6px 0 0; font-size: 16px; font-weight: 600; overflow-wrap: anywhere; }
.metric dt, .result-meta { color: var(--muted); font-size: 13px; }
.result-details { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr)); gap: 20px; margin-top: 16px; }
.result-details h3 { margin: 0 0 8px; font-size: 14px; }
.result-details dl { margin: 0; }
.signals { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 120px), 1fr)); column-gap: 14px; }
.risk-score { grid-column: 1 / -1; }
.detail-line { min-width: 0; display: flex; justify-content: space-between; gap: 8px; align-items: baseline; padding: 7px 0; border-bottom: 1px solid var(--border); }
.detail-line dt { flex: none; color: var(--muted); font-size: 13px; }
.detail-line dd { margin: 0; min-width: 0; text-align: right; overflow-wrap: anywhere; }
.result-meta { display: flex; flex-wrap: wrap; gap: 16px; margin-top: 16px; }
</style>
