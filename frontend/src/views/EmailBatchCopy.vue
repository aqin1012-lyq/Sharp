<template>
  <el-card shadow="never" class="batch-copy">
    <el-form inline class="filters" @submit.prevent="applyFilters">
      <el-form-item label="邮箱类型">
        <el-select v-model="draftType" class="type-filter">
          <el-option label="全部类型" value="all" />
          <el-option label="Gmail" value="gmail" />
          <el-option label="012e" value="012e" />
          <el-option label="Outlook" value="outlook" />
          <el-option label="其他" value="other" />
        </el-select>
      </el-form-item>
      <el-form-item label="关键词">
        <el-input v-model="draftKeyword" class="keyword-filter" placeholder="邮箱 / 备用邮箱 / UUID" clearable />
      </el-form-item>
      <el-button native-type="submit">查询</el-button>
    </el-form>

    <div class="actions">
      <el-button type="primary" :icon="CopyDocument" :disabled="!selected.size || loading" @click="copySelected(['email', 'password'])">
        复制邮箱和密码
      </el-button>
      <el-button :disabled="!selected.size || loading" @click="copySelected(['email'])">复制邮箱</el-button>
      <el-button :disabled="!selected.size || loading" @click="copySelected(['password'])">复制密码</el-button>
      <el-button text :disabled="!selected.size" @click="selected.clear()">清空选择</el-button>
      <span role="status">已选 {{ selected.size }} 条</span>
    </div>
    <p class="format-hint">粘贴到 Excel 后，每个账号占一行，未录入的密码留空。</p>

    <section v-if="selectedAccounts.length" class="copy-order" aria-label="复制顺序">
      <div class="order-heading">
        <h2>复制顺序</h2>
        <span v-if="selectedAccounts.length > 1" class="muted">拖动行调整位置</span>
      </div>
      <ol class="order-list" role="list">
        <li
          v-for="(row, index) in selectedAccounts"
          :key="row.id"
          class="order-row"
          :class="{
            dragging: row.id === draggedId,
            'drop-target': row.id === dragTargetId && row.id !== draggedId
          }"
          :draggable="selectedAccounts.length > 1"
          @dragstart="startDrag(row.id, $event)"
          @dragover="dragOver(row.id, $event)"
          @drop.prevent="dropRow(row.id)"
          @dragend="resetDrag"
        >
          <el-icon v-if="selectedAccounts.length > 1" class="drag-grip" aria-hidden="true"><Rank /></el-icon>
          <span class="order-index" aria-hidden="true">{{ index + 1 }}</span>
          <span class="data-cell">{{ row.email }}</span>
          <div v-if="selectedAccounts.length > 1" class="order-buttons">
            <el-button size="small" :disabled="index === 0" @click="moveSelected(index, index - 1)">上移</el-button>
            <el-button size="small" :disabled="index === selectedAccounts.length - 1" @click="moveSelected(index, index + 1)">下移</el-button>
          </div>
        </li>
      </ol>
    </section>

    <el-table v-loading="loading" :data="accounts" row-key="id" border>
      <el-table-column width="52" align="center">
        <template #header>
          <el-checkbox
            :model-value="allOnPageSelected"
            :indeterminate="selectedOnPage > 0 && !allOnPageSelected"
            :disabled="loading || !selectableAccounts.length"
            aria-label="全选本页可复制的邮箱"
            title="全选本页可复制的邮箱"
            @change="selectPage"
          />
        </template>
        <template #default="{ row }">
          <el-checkbox
            :model-value="selected.has(row.id)"
            :disabled="loading || !canCopy(row)"
            :aria-label="row.email ? `选择 ${row.email}` : '选择邮箱记录'"
            @change="selectAccount(row, $event)"
          />
        </template>
      </el-table-column>
      <el-table-column label="邮箱" min-width="230">
        <template #default="{ row }">
          <span class="data-cell">{{ row.email || '未录入' }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="emailType" label="邮箱类型" min-width="110" />
      <el-table-column label="密码" min-width="100">
        <template #default="{ row }">
          <span v-if="row.password" aria-label="密码已隐藏">••••••••</span>
          <span v-else class="muted">未录入</span>
        </template>
      </el-table-column>
      <template #empty>
        <el-button v-if="loadFailed" text type="primary" @click="loadAccounts">加载失败，点击重试</el-button>
        <span v-else>{{ loading ? '正在加载邮箱' : '没有符合条件的邮箱' }}</span>
      </template>
    </el-table>

    <el-pagination
      v-if="total > pageSize"
      v-model:current-page="page"
      class="pagination"
      :page-size="pageSize"
      :total="total"
      :disabled="loading"
      layout="prev, pager, next, total"
      :pager-count="5"
    />
  </el-card>

  <el-dialog v-model="manualCopyOpen" title="手动复制" width="min(560px, 90vw)" @close="manualCopyText = ''">
    <p class="manual-hint">浏览器未能写入剪贴板。选中文本后，使用系统的复制快捷键。</p>
    <el-input
      :model-value="manualCopyText"
      type="textarea"
      :rows="8"
      aria-label="待复制的内容"
      readonly
      @focus="$event.target.select()"
    />
  </el-dialog>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CopyDocument, Rank } from '@element-plus/icons-vue'
import { listEmail } from '../api/email'

const pageSize = 50
const page = ref(1)
const total = ref(0)
const accounts = ref([])
const loading = ref(false)
const loadFailed = ref(false)
const draftType = ref('all')
const draftKeyword = ref('')
const filters = ref({})
const selected = ref(new Map())
const draggedId = ref(null)
const dragTargetId = ref(null)
const manualCopyOpen = ref(false)
const manualCopyText = ref('')
let requestId = 0

const selectableAccounts = computed(() => accounts.value.filter(canCopy))
const selectedAccounts = computed(() => Array.from(selected.value.values()))
const selectedOnPage = computed(() => selectableAccounts.value.filter((row) => selected.value.has(row.id)).length)
const allOnPageSelected = computed(() => selectedOnPage.value > 0 && selectedOnPage.value === selectableAccounts.value.length)

function canCopy(row) {
  return Boolean(row.email?.trim())
}

function selectAccount(row, checked) {
  if (checked) {
    selected.value.set(row.id, row)
  } else {
    selected.value.delete(row.id)
  }
}

function selectPage(checked) {
  for (const row of selectableAccounts.value) {
    selectAccount(row, checked)
  }
}

function moveSelected(index, target) {
  const rows = selectedAccounts.value.slice()
  if (index < 0 || target < 0 || target >= rows.length || index === target) return
  const [row] = rows.splice(index, 1)
  rows.splice(target, 0, row)
  selected.value = new Map(rows.map((account) => [account.id, account]))
}

function startDrag(id, event) {
  draggedId.value = id
  event.dataTransfer.effectAllowed = 'move'
  event.dataTransfer.setData('text/plain', 'copy-order')
}

function dragOver(id, event) {
  if (draggedId.value === null) return
  event.preventDefault()
  event.dataTransfer.dropEffect = 'move'
  dragTargetId.value = id
}

function dropRow(id) {
  const rows = selectedAccounts.value
  moveSelected(rows.findIndex((row) => row.id === draggedId.value), rows.findIndex((row) => row.id === id))
  resetDrag()
}

function resetDrag() {
  draggedId.value = null
  dragTargetId.value = null
}

function applyFilters() {
  page.value = 1
  filters.value = {
    emailType: draftType.value === 'all' ? undefined : draftType.value,
    keyword: draftKeyword.value.trim() || undefined
  }
}

async function loadAccounts() {
  const currentRequest = ++requestId
  loading.value = true
  loadFailed.value = false
  try {
    const { data } = await listEmail({ ...filters.value, page: page.value, size: pageSize })
    if (currentRequest !== requestId) return
    total.value = data.total
    const lastPage = Math.max(1, Math.ceil(total.value / pageSize))
    if (page.value > lastPage) {
      page.value = lastPage
      return
    }
    accounts.value = data.records.map(({ id, email, emailType, password }) => ({ id, email, emailType, password }))
    for (const row of accounts.value) {
      if (selected.value.has(row.id)) selectAccount(row, canCopy(row))
    }
  } catch {
    if (currentRequest !== requestId) return
    accounts.value = []
    loadFailed.value = true
  } finally {
    if (currentRequest === requestId) loading.value = false
  }
}

function formatTsvCell(value, keepEmpty) {
  const text = value ?? ''
  // 单列空记录需要显式的空单元格，避免末行被视为结尾换行。
  if (keepEmpty && text === '') return '""'
  return /["\t\r\n]/.test(text) ? '"' + text.replaceAll('"', '""') + '"' : text
}

async function copySelected(fields) {
  const rows = selectedAccounts.value
  const singleColumn = fields.length === 1
  const text = rows.map((row) => {
    return fields.map((field) => formatTsvCell(row[field], singleColumn)).join('\t')
  }).join('\n')
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`已复制 ${rows.length} 条`)
  } catch {
    manualCopyText.value = text
    manualCopyOpen.value = true
  }
}

watch([page, filters], loadAccounts, { immediate: true })
</script>

<style scoped>
.filters {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 12px;
  margin-bottom: 16px;
}
.filters :deep(.el-form-item) { margin: 0; }
.type-filter { width: 130px; }
.keyword-filter { width: 220px; }
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.actions :deep(.el-button + .el-button) { margin-left: 0; }
.format-hint { margin: 0 0 12px; }
.format-hint, .muted { color: var(--muted); }
.copy-order {
  margin-bottom: 16px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--ground);
}
.order-heading { display: flex; flex-wrap: wrap; align-items: baseline; gap: 8px; margin-bottom: 8px; }
.order-heading h2 { margin: 0; font-size: 14px; }
.order-heading .muted { font-size: 12px; }
.order-list {
  list-style: none;
  display: grid;
  gap: 5px;
  margin: 0;
  padding: 0;
  max-height: 220px;
  overflow: auto;
}
.order-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border: 1px solid var(--border);
  border-radius: 6px;
  background: var(--surface);
}
.order-row[draggable='true'] { cursor: grab; user-select: none; }
.order-row.dragging { opacity: .5; cursor: grabbing; }
.order-row.drop-target { border-color: var(--accent); background: var(--accent-soft); }
.drag-grip, .order-index { color: var(--muted); flex: none; }
.order-index { min-width: 2ch; font: 12px var(--mono); }
.order-row .data-cell { min-width: 0; overflow-wrap: anywhere; }
.order-buttons { display: flex; flex: none; gap: 4px; margin-left: auto; }
.order-buttons :deep(.el-button + .el-button) { margin-left: 0; }
.pagination { justify-content: flex-end; margin-top: 16px; }
.manual-hint { margin: 0 0 12px; color: var(--muted); }
</style>
