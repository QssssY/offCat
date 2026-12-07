<template>
  <div class="section-skills">
    <div class="section-header" @click="expanded = !expanded">
      <span class="section-label">专业技能</span>
      <span class="expand-icon">{{ expanded ? '▼' : '▶' }}</span>
    </div>
    <div v-show="expanded" class="section-content">
      <SkillTagInput
        :model-value="modelValue"
        @update:model-value="$emit('update:modelValue', $event)"
      />
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import SkillTagInput from './SkillTagInput.vue'

defineProps({
  modelValue: { type: Array, default: () => [] }
})

defineEmits(['update:modelValue'])
const expanded = ref(true)
</script>

<style scoped>
.section-skills {
  border: 1px solid var(--border-card);
  border-radius: 8px;
  overflow: hidden;
  margin-bottom: 12px;
}

</style>

<style scoped src="./sectionPanel.css"></style>
