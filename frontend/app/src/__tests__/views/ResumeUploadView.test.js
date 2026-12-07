import { describe, expect, it, vi } from 'vitest'
import { shallowMount } from '@vue/test-utils'
import UploadView from '@/views/resume/UploadView.vue'
import { uploadResume } from '@/api/resume'

vi.mock('vue-router', () => ({ useRouter: () => ({ push: vi.fn() }) }))
vi.mock('@/api/resume', () => ({ uploadResume: vi.fn().mockResolvedValue({ data: 'task' }) }))
vi.mock('@/api/onboarding', () => ({ completeOnboardingTask: vi.fn().mockResolvedValue({}) }))
vi.mock('@/router/routeLoaders', () => ({ prefetchUserRoute: vi.fn() }))
vi.mock('@/utils/auth', () => ({ isLoggedIn: () => true }))
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const sourceFile = (path) => readFileSync(resolve(process.cwd(), path), 'utf8')

describe('ResumeUploadView', () => {
  it('keeps the last valid PDF selected and submits it after a rejected replacement', async () => {
    const wrapper = shallowMount(UploadView, { global: { renderStubDefaultSlot: true } })
    const pdf = new File(['resume'], 'A.pdf')
    wrapper.vm.handleFileChange({ raw: pdf })
    wrapper.vm.handleFileChange({ raw: new File(['invalid'], 'B.docx') })
    await wrapper.vm.$nextTick()
    expect(wrapper.get('.file-error').text()).toContain('B.docx 未选用')
    expect(wrapper.get('.file-name').text()).toBe('A.pdf')
    await wrapper.vm.handleSubmit()
    expect(uploadResume).toHaveBeenCalledWith(pdf)
    wrapper.unmount()
  })
  it('prefetches the resume result route while the upload request is in flight', () => {
    const source = sourceFile('src/views/resume/UploadView.vue')

    expect(source).toContain("import { prefetchUserRoute } from '@/router/routeLoaders'")
    expect(source).toContain('let resumeResultPrefetchPromise = null')
    expect(source).toMatch(/resumeResultPrefetchPromise\s*=\s*prefetchUserRoute\('\/resume\/result'\)/)
    expect(source).toMatch(/await\s+resumeResultPrefetchPromise[\s\S]*await\s+router\.push\(`\/resume\/result\/\$\{taskId\}`\)/)
    expect(source).toMatch(/await\s+router\.push\(`\/resume\/result\/\$\{taskId\}`\)/)
  })
})
