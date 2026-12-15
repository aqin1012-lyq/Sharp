<template>
  <el-tabs v-model="activeTab" class="proxy-tabs" aria-label="代理工具">
    <el-tab-pane label="代理格式转换" name="format" lazy>
      <ProxyFormat />
    </el-tab-pane>
    <el-tab-pane label="代理质量检测" name="quality" lazy>
      <ProxyQuality />
    </el-tab-pane>
  </el-tabs>
</template>

<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ProxyFormat from './ProxyFormat.vue'
import ProxyQuality from './ProxyQuality.vue'

const route = useRoute()
const router = useRouter()
const activeTab = computed({
  get: () => route.query.tab === 'quality' ? 'quality' : 'format',
  set: (tab) => router.push({ query: { ...route.query, tab }, hash: route.hash })
})
</script>

<style scoped>
.proxy-tabs :deep(.el-tabs__header) { margin-bottom: 18px; }
.proxy-tabs :deep(.el-tabs__nav-wrap::after) { background-color: var(--border); }
</style>
