<template>
  <div class="rich-block-editor" :style="editorInlineStyle">
    <EditorContent v-if="editor" :editor="editor" class="rich-block-content" />
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, watch } from 'vue'
import { Editor, EditorContent } from '@tiptap/vue-3'
import { createResumeEditorCommands, createResumeEditorExtensions } from './resumeRichEditor'
import { sanitizeRichTextHtml } from './resumeSanitizer'

const props = defineProps({
  block: {
    type: Object,
    required: true,
  },
  mode: {
    type: String,
    default: 'preview',
  },
})

const emit = defineEmits([
  'update-html',
  'focus',
  'request-insert-after',
  'request-remove-empty',
])

const createEditor = () => {
  return new Editor({
    editable: props.mode === 'preview',
    content: sanitizeRichTextHtml(props.block.html) || '<p></p>',
    extensions: createResumeEditorExtensions(),
    editorProps: {
      transformPastedHTML(html) {
        return sanitizeRichTextHtml(html)
      },
      attributes: {
        class: 'rich-block-prosemirror',
      },
      handleKeyDown(view, event) {
        if (event.ctrlKey && event.key === 'Enter') {
          event.preventDefault()
          editor.commands.setHardBreak()
          return true
        }

        if (!event.ctrlKey && event.key === 'Enter') {
          event.preventDefault()
          emit('request-insert-after', props.block.id)
          return true
        }

        if ((event.key === 'Backspace' || event.key === 'Delete') && isEditorEmpty()) {
          event.preventDefault()
          emit('request-remove-empty', props.block.id)
          return true
        }

        return false
      },
    },
    onFocus() {
      emit('focus', props.block.id)
    },
    onUpdate({ editor }) {
      emit('update-html', {
        id: props.block.id,
        html: editor.getHTML(),
      })
    },
  })
}

const editor = createEditor()

const editorInlineStyle = computed(() => {
  return {
    fontSize: props.block.style?.fontSize ? `${props.block.style.fontSize}px` : undefined,
    fontWeight: props.block.style?.fontWeight || undefined,
  }
})

const isEditorEmpty = () => {
  return editor.isEmpty || !editor.getText().trim()
}

watch(
  () => props.block.html,
  (nextHtml) => {
    if (!editor || editor.isDestroyed) {
      return
    }
    if (nextHtml === editor.getHTML()) {
      return
    }
    editor.commands.setContent(sanitizeRichTextHtml(nextHtml) || '<p></p>', false)
  },
)

watch(
  () => props.mode,
  (nextMode) => {
    editor.setEditable(nextMode === 'preview')
  },
)

onBeforeUnmount(() => {
  editor?.destroy()
})

defineExpose(createResumeEditorCommands(editor))
</script>

<style scoped>
.rich-block-editor {
  min-width: 0;
}

.rich-block-content :deep(.rich-block-prosemirror) {
  outline: none;
  min-height: 24px;
  line-height: inherit;
  color: inherit;
  white-space: normal;
  word-break: break-word;
}

.rich-block-content :deep(.rich-block-prosemirror p) {
  margin: 0;
}

.rich-block-content :deep(.rich-block-prosemirror p + p) {
  margin-top: 8px;
}

.rich-block-content :deep(.rich-block-prosemirror .ProseMirror-trailingBreak) {
  display: none;
}
</style>
