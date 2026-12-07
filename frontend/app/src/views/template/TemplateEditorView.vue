<template>
  <div class="template-editor-view">
    <!-- 顶部工具栏 -->
    <div class="editor-toolbar">
      <div class="toolbar-left">
        <FeatureIcon name="template-editor" size="sm" class="toolbar-icon" />
        <el-button text @click="goBack">
          ← 返回模板库
        </el-button>
        <span class="template-name" v-if="currentTemplate">{{ currentTemplate.name }}</span>
      </div>
      <div class="toolbar-right">
        <span class="draft-status" role="status">{{ draftStatus }}</span>
        <el-button v-if="hasDraft" text @click="restoreExample">恢复模板示例</el-button>
        <ExportToolbar
          :target-ref="previewRef"
          :file-name="currentTemplate?.name || '简历'"
          :template-css="templateStyle"
        />
      </div>
    </div>

    <!-- 编辑器主体 -->
    <div class="editor-body">
      <!-- 左侧编辑面板 -->
      <div class="editor-panel" v-show="!isMobile || mobileTab === 'edit'">
        <ResumeEditor />
      </div>

      <!-- 右侧预览 -->
      <div class="preview-panel" v-show="!isMobile || mobileTab === 'preview'">
        <div class="preview-paper-wrapper">
          <div class="preview-paper" ref="previewRef">
            <component :is="'style'" v-html="templateStyle" />
            <TemplateRenderer
              v-if="store.resumeData"
              :template-id="store.templateId"
              :resume-data="store.resumeData"
              :sections-config="store.sectionsConfig"
            />
          </div>
        </div>
      </div>
    </div>

    <!-- 移动端切换标签 -->
    <div class="mobile-tabs">
      <button
        class="tab-btn"
        :class="{ active: mobileTab === 'edit' }"
        @click="mobileTab = 'edit'"
      >编辑</button>
      <button
        class="tab-btn"
        :class="{ active: mobileTab === 'preview' }"
        @click="mobileTab = 'preview'"
      >预览</button>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onUnmounted, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { useRoute, useRouter } from 'vue-router'
import { useTemplateEditorStore } from '@/stores/templateEditor.js'
import { useUserStore } from '@/stores/user.js'
import { templates } from '@/data/templates.js'
import TemplateRenderer from '@/components/template/TemplateRenderer.vue'
import ResumeEditor from '@/components/template/ResumeEditor.vue'
import ExportToolbar from '@/components/template/ExportToolbar.vue'
import FeatureIcon from '@/components/common/FeatureIcon.vue'

const route = useRoute()
const router = useRouter()
const store = useTemplateEditorStore()
const userStore = useUserStore()
const draftStatus = ref('')
const hasDraft = ref(false)
let activeKey = ''
let exampleData = null
let dirty = false
let saveTimer

const previewRef = ref(null)
const templateStyle = ref('')
const mobileTab = ref('edit')

// 移动端检测：控制编辑/预览面板切换
const isMobile = ref(false)
const mobileQuery = window.matchMedia('(max-width: 768px)')
const updateMobile = (e) => { isMobile.value = e.matches }
mobileQuery.addEventListener('change', updateMobile)
isMobile.value = mobileQuery.matches

const currentTemplate = computed(() => {
  return templates.find(t => t.id === route.params.templateId)
})

function showSavedTime(time) {
  draftStatus.value = '已保存到本机 ' + new Date(time).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
}

function saveDraft() {
  clearTimeout(saveTimer)
  if (!activeKey || !dirty) return
  try {
    const savedAt = Date.now()
    localStorage.setItem(activeKey, JSON.stringify({ resumeData: store.resumeData, sectionsConfig: store.sectionsConfig, savedAt }))
    dirty = false
    showSavedTime(savedAt)
  } catch {
    draftStatus.value = '本机保存失败，请在离开前导出'
  }
}

const unsubscribe = store.$subscribe(() => {
  if (!activeKey) return
  dirty = true
  hasDraft.value = true
  draftStatus.value = '正在保存…'
  clearTimeout(saveTimer)
  saveTimer = setTimeout(saveDraft, 350)
}, { flush: 'sync' })

watch([() => route.params.templateId, () => userStore.userInfo?.id], async ([id, owner], _, onCleanup) => {
  saveDraft()
  activeKey = ''
  dirty = false
  hasDraft.value = false
  draftStatus.value = ''
  store.$patch({ resumeData: null })
  let current = true
  onCleanup(() => { current = false })
  if (!id || owner == null) return
  const key = `resume-draft:v1:${owner}:${id}`
  try {
    const contentModule = await import(`@/data/contents/${id}.js`)
    const styleModule = await import(`@/data/styles/${id}.css?raw`)
    if (!current) return
    exampleData = contentModule.default
    let draft
    try {
      draft = JSON.parse(localStorage.getItem(key))
    } catch {
      draftStatus.value = '本机草稿无法读取'
    }
    if (draft?.resumeData?.basic && Array.isArray(draft.sectionsConfig)) {
      store.loadTemplate(id, draft.resumeData, draft.sectionsConfig)
      hasDraft.value = true
      showSavedTime(draft.savedAt)
    } else {
      store.loadTemplate(id, exampleData)
    }
    templateStyle.value = styleModule.default
    activeKey = key
  } catch (e) {
    if (!current) return
    console.error('加载模板失败:', e)
    router.push('/templates')
  }
}, { immediate: true })

async function restoreExample() {
  const key = activeKey
  try {
    await ElMessageBox.confirm('恢复后将清除此模板的本机草稿。', '恢复模板示例', { confirmButtonText: '恢复', cancelButtonText: '取消' })
  } catch { return }
  if (!key || key !== activeKey) return
  try {
    localStorage.removeItem(key)
  } catch {
    draftStatus.value = '清除草稿失败'
    return
  }
  clearTimeout(saveTimer)
  activeKey = ''
  store.loadTemplate(store.templateId, exampleData)
  activeKey = key
  dirty = false
  hasDraft.value = false
  draftStatus.value = ''
}

function goBack() {
  router.push('/templates')
}

window.addEventListener('pagehide', saveDraft)

onUnmounted(() => {
  saveDraft()
  activeKey = ''
  unsubscribe()
  window.removeEventListener('pagehide', saveDraft)
  mobileQuery.removeEventListener('change', updateMobile)
})

</script>

<style scoped>
.template-editor-view {
  height: 100vh;
  display: flex;
  flex-direction: column;
  background: var(--bg-page);
}

.editor-toolbar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  padding: 8px 16px;
  background: var(--bg-header);
  border-bottom: 1px solid var(--border-card);
  flex-shrink: 0;
}

.toolbar-right {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.draft-status {
  color: var(--text-muted);
  font-size: 12px;
}

.toolbar-left {
  display: flex;
  align-items: center;
  gap: 16px;
}

.toolbar-icon {
  flex-shrink: 0;
}

.template-name {
  font-size: 16px;
  font-weight: 600;
  color: var(--text-title);
}

.editor-body {
  flex: 1;
  display: flex;
  overflow: hidden;
}

.editor-panel {
  width: 40%;
  min-width: 320px;
  border-right: 1px solid var(--border-card);
  overflow-y: auto;
  background: var(--bg-card);
}

.preview-panel {
  flex: 1;
  overflow-y: auto;
  display: flex;
  justify-content: center;
  padding: 24px;
  background: #e5e7eb;
}

.preview-paper-wrapper {
  width: 100%;
  max-width: 680px;
}

.preview-paper {
  background: #fff;
  box-shadow: 0 2px 12px rgba(0, 0, 0, 0.1);
  min-height: 960px;
}

.mobile-tabs {
  display: none;
}

@media (max-width: 768px) {
  .editor-body {
    flex-direction: column;
  }

  .editor-panel {
    width: 100%;
    min-width: unset;
    border-right: none;
  }

  .preview-panel {
    width: 100%;
  }

  .mobile-tabs {
    display: flex;
    border-top: 1px solid var(--border-card);
    background: var(--bg-card);
  }

  .tab-btn {
    flex: 1;
    padding: 10px;
    border: none;
    background: none;
    font-size: 14px;
    cursor: pointer;
    color: var(--text-muted);
  }

  .tab-btn.active {
    color: var(--orange-main);
    font-weight: 600;
    border-bottom: 2px solid var(--orange-main);
  }
}
</style>
