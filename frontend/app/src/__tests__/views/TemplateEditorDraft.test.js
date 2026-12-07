import { shallowMount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { expect, it, vi } from 'vitest'
import { ElMessageBox } from 'element-plus'
import { useTemplateEditorStore } from '@/stores/templateEditor'
import { useUserStore } from '@/stores/user'
import TemplateEditorView from '@/views/template/TemplateEditorView.vue'

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { templateId: 'design-creative' } }),
  useRouter: () => ({ push: vi.fn() }),
}))
vi.mock('@/api/auth', () => ({ getCurrentUser: vi.fn(), login: vi.fn() }))
vi.mock('@/components/template/ExportToolbar.vue', () => ({ default: { template: '<div />' } }))

it('restores local edits and section order for the owner and resets only their template', async () => {
  localStorage.clear()
  const pinia = createPinia()
  const user = useUserStore(pinia)
  const editor = useTemplateEditorStore(pinia)
  const open = () => shallowMount(TemplateEditorView, { global: { plugins: [pinia] } })
  user.userInfo = { id: 1 }
  let wrapper = open()
  try {
    await vi.waitFor(() => expect(editor.resumeData?.basic).toBeTruthy())
    const exampleName = editor.resumeData.basic.name
    editor.updateBasic('name', '我的简历')
    editor.reorderSections(1, 0)
    wrapper.unmount()
    wrapper = open()
    await vi.waitFor(() => expect(editor.resumeData?.basic.name).toBe('我的简历'))
    expect(editor.sectionsConfig[0].key).toBe('skills')
    user.userInfo = { id: 2 }
    await vi.waitFor(() => expect(editor.resumeData?.basic.name).toBe(exampleName))
    editor.updateBasic('name', '另一个账号')
    user.userInfo = { id: 1 }
    await vi.waitFor(() => expect(editor.resumeData?.basic.name).toBe('我的简历'))
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm')
    await wrapper.vm.restoreExample()
    expect(editor.resumeData.basic.name).toBe(exampleName)
    expect(editor.sectionsConfig[0].key).toBe('summary')
    user.userInfo = { id: 2 }
    await vi.waitFor(() => expect(editor.resumeData?.basic.name).toBe('另一个账号'))
  } finally {
    wrapper.unmount()
    vi.restoreAllMocks()
  }
})
