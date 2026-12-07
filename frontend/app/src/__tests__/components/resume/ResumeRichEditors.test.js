import { mount } from '@vue/test-utils'
import { EditorContent } from '@tiptap/vue-3'
import { expect, it } from 'vitest'
import InlineEditor from '@/components/resume/ResumeInlineRichEditor.vue'
import BlockEditor from '@/components/resume/ResumeRichBlockEditor.vue'

it.each([
  ['field', InlineEditor],
  ['block', BlockEditor],
])('%s formats only the selection and reports changes to its parent', (prop, component) => {
  const html = '<p>abcd</p>'
  const wrapper = mount(component, { props: { [prop]: { id: 'example', html } } })
  try {
    const editor = wrapper.getComponent(EditorContent).props('editor')
    const commands = wrapper.vm
    expect(commands.toggleBoldSelection()).toBe(false)
    expect(commands.adjustSelectionFontSize(2)).toBe(false)
    expect(commands.resetSelectionStyle()).toBe(false)
    expect(wrapper.emitted('update-html')).toBeUndefined()

    editor.commands.setTextSelection({ from: 2, to: 4 })
    expect(commands.toggleBoldSelection()).toBe(true)
    expect(editor.getHTML()).toBe('<p>a<strong>bc</strong>d</p>')
    for (const [delta, size] of [[2, '16'], [100, '36'], [-100, '12']]) {
      expect(commands.adjustSelectionFontSize(delta)).toBe(true)
      expect(editor.getAttributes('textStyle').fontSize).toBe(size)
    }
    expect(commands.resetSelectionStyle()).toBe(true)
    expect(editor.getHTML()).toBe(html)
    expect(wrapper.emitted('update-html').at(-1)).toEqual([{ id: 'example', html }])
    commands.focusEditor()
    expect(editor.state.selection.from).toBe(5)
    commands.blurEditor()
  } finally {
    wrapper.unmount()
  }
})
