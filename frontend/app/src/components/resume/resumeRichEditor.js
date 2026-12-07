import StarterKit from '@tiptap/starter-kit'
import HardBreak from '@tiptap/extension-hard-break'
import { TextStyle } from '@tiptap/extension-text-style'
import { FontSize, FONT_SIZE_MAX, FONT_SIZE_MIN } from './extensions/fontSize'

export function createResumeEditorExtensions() {
  return [
    StarterKit.configure({
      heading: false,
      blockquote: false,
      code: false,
      codeBlock: false,
      horizontalRule: false,
      orderedList: false,
      bulletList: false,
      listItem: false,
      strike: false,
      italic: false,
      hardBreak: false,
    }),
    TextStyle,
    FontSize,
    HardBreak.configure({ keepMarks: true }),
  ]
}

export function createResumeEditorCommands(editor) {
  const hasSelection = () => {
    const { from, to } = editor.state.selection
    return from !== to
  }

  return {
    focusEditor() {
      editor.commands.focus('end')
    },
    blurEditor() {
      editor.commands.blur()
    },
    toggleBoldSelection() {
      if (!hasSelection()) return false
      editor.chain().focus().toggleBold().run()
      return true
    },
    adjustSelectionFontSize(delta) {
      if (!hasSelection()) return false
      const currentSize = Number.parseFloat(editor.getAttributes('textStyle').fontSize || '14') || 14
      const nextSize = Math.min(FONT_SIZE_MAX, Math.max(FONT_SIZE_MIN, currentSize + delta))
      editor.chain().focus().setFontSize(String(nextSize)).run()
      return true
    },
    resetSelectionStyle() {
      if (!hasSelection()) return false
      editor.chain().focus().unsetBold().unsetFontSize().run()
      return true
    },
  }
}
