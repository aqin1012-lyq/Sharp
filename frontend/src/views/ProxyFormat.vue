<template>
  <el-card shadow="never" class="converter">
    <p class="intro">每行粘贴一条代理。可在代理链接和四字段文本之间转换，也可调整四个字段的顺序。</p>

    <div class="panes">
      <section v-for="pane in panes" :key="pane.key" class="pane" :aria-labelledby="`${pane.key}-title`">
        <h2 :id="`${pane.key}-title`">{{ pane.title }}</h2>
        <div class="settings">
          <label>
            <span>格式</span>
            <el-select v-model="pane.style" :aria-label="`${pane.title}格式`">
              <el-option v-if="pane.key === 'input'" label="自动识别链接和四字段文本" value="auto" />
              <el-option label="协议://账号:密码@IP:端口" value="url" />
              <el-option label="四字段文本" value="fields" />
            </el-select>
          </label>
          <label v-if="pane.style !== 'url'">
            <span>字段分隔符</span>
            <el-select v-model="pane.separator" :aria-label="`${pane.title}字段分隔符`">
              <el-option v-for="item in separators" :key="item.value" v-bind="item" />
            </el-select>
          </label>
          <label v-if="pane.key === 'input'">
            <span>无前缀时使用</span>
            <el-select v-model="defaultProtocol" aria-label="默认协议">
              <el-option v-for="item in proxyProtocols" :key="item" :label="item.toUpperCase()" :value="item" />
            </el-select>
          </label>
        </div>

        <div v-if="pane.style !== 'url'" class="fields">
          <span class="field-label">四字段顺序</span>
          <div class="field-selects">
            <el-select
              v-for="(field, index) in pane.order"
              :key="index"
              :model-value="field"
              :aria-label="`${pane.title}第 ${index + 1} 个字段`"
              @change="changeOrder(pane, index, $event)"
            >
              <el-option v-for="option in proxyFields" :key="option.key" :label="option.label" :value="option.key" />
            </el-select>
          </div>
          <el-checkbox v-if="pane.key === 'output'" v-model="pane.includeProtocol">保留协议前缀</el-checkbox>
        </div>

        <el-input
          v-if="pane.key === 'input'"
          v-model="input"
          type="textarea"
          :rows="9"
          aria-label="原始代理"
          :spellcheck="false"
          autocomplete="off"
          placeholder="http://192.0.2.10:8080:demo:sample"
        />
        <el-input
          v-else
          ref="outputField"
          :model-value="output"
          type="textarea"
          :rows="9"
          aria-label="转换结果"
          :spellcheck="false"
          placeholder="http://demo:sample@192.0.2.10:8080"
          readonly
        />
      </section>
    </div>

    <div class="actions">
      <el-button type="primary" :disabled="!input.trim()" @click="convert">转换</el-button>
      <el-button :disabled="!output" @click="copyOutput">复制结果</el-button>
      <el-button text :disabled="!input && !result" @click="input = ''; result = null">清空</el-button>
      <span v-if="result" role="status">成功 {{ result.lines.length }} 条，失败 {{ result.errors.length }} 条</span>
    </div>
    <details v-if="result?.errors.length" class="errors" open>
      <summary>查看失败原因</summary>
      <ul>
        <li v-for="error in result.errors" :key="error.row">第 {{ error.row }} 行　{{ error.reason }}</li>
      </ul>
    </details>
  </el-card>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { defaultProxyOrder, formatProxy, parseProxy, proxyFields, proxyProtocols } from '../utils/proxyFormat'

const separators = [
  { label: '冒号 :', value: ':' },
  { label: '中文冒号 ：', value: '：' },
  { label: '竖线 |', value: '|' },
  { label: '制表符 Tab', value: '\t' }
]
const panes = reactive([
  { key: 'input', title: '原始代理', style: 'auto', separator: ':', order: [...defaultProxyOrder] },
  { key: 'output', title: '转换结果', style: 'url', separator: ':', order: [...defaultProxyOrder], includeProtocol: false }
])
const defaultProtocol = ref('http')
const input = ref('')
const result = ref(null)
const output = computed(() => result.value?.lines.join('\n') ?? '')
const outputField = ref(null)

watch([input, defaultProtocol, panes], () => { result.value = null })

function changeOrder(pane, index, field) {
  const other = pane.order.indexOf(field)
  pane.order[other] = pane.order[index]
  pane.order[index] = field
}

function convert() {
  const [inputSettings, outputSettings] = panes
  const lines = []
  const errors = []
  input.value.split(/\r\n|\n|\r/).forEach((line, index) => {
    if (!line.trim()) return
    try {
      const proxy = parseProxy(line, { ...inputSettings, protocol: defaultProtocol.value })
      lines.push(formatProxy(proxy, outputSettings))
    } catch (error) {
      errors.push({ row: index + 1, reason: error.message })
    }
  })
  result.value = { lines, errors }
}

async function copyOutput() {
  try {
    await navigator.clipboard.writeText(output.value)
    ElMessage.success('已复制转换结果')
  } catch {
    outputField.value?.[0]?.textarea?.focus()
    outputField.value?.[0]?.textarea?.select()
    ElMessage.info('请使用复制快捷键复制转换结果')
  }
}
</script>

<style scoped>
.intro { color: var(--muted); margin: 0 0 20px; line-height: 1.6; }
.panes { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.pane { display: flex; flex-direction: column; gap: 12px; min-width: 0; padding: 16px; border: 1px solid var(--border); border-radius: 12px; }
.pane h2 { margin: 0; color: var(--ink); font-size: 16px; }
.settings { display: flex; flex-wrap: wrap; gap: 10px; }
.settings label { display: flex; flex: 1 1 110px; flex-direction: column; gap: 5px; min-width: 0; }
.settings label:first-child { flex-basis: 220px; }
.settings label > span, .field-label { color: var(--muted); font-size: 12px; }
.fields { display: grid; gap: 5px; }
.field-selects { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 6px; }
.pane > :deep(.el-textarea) { margin-top: auto; }
.pane :deep(textarea) { font-family: var(--mono); font-size: 13px; line-height: 1.6; }
.actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 16px; }
.actions > .el-button { margin-left: 0; }
.actions > span { color: var(--muted); font-size: 13px; margin-left: auto; }
.errors { color: var(--bad); margin-top: 16px; }
.errors summary { cursor: pointer; }
.errors ul { margin: 8px 0 0; max-height: 160px; overflow: auto; padding-left: 24px; }
.errors li { margin: 4px 0; }
@media (max-width: 1080px) {
  .panes { grid-template-columns: 1fr; }
}
@media (max-width: 620px) {
  .field-selects { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
