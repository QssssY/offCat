import { ElMessageBox } from 'element-plus'

export const ADMIN_HIDE_REASON_MAX_LENGTH = 200

export const DETAIL_TITLE_COLLAPSE_LENGTH = 80

export const validateAdminHideReason = (value) => {
  const normalized = value?.trim() || ''
  if (!normalized) return '请输入下架原因'
  if (normalized.length > ADMIN_HIDE_REASON_MAX_LENGTH) {
    return `下架原因不能超过${ADMIN_HIDE_REASON_MAX_LENGTH}字`
  }
  return true
}

export const normalizeAdminHideReason = (value) => value.trim()

export async function promptAdminHideReason() {
  const { value } = await ElMessageBox.prompt('请填写下架原因，系统会通知发帖用户。', '下架帖子', {
    confirmButtonText: '确认下架',
    cancelButtonText: '取消',
    inputType: 'textarea',
    inputPlaceholder: '请填写200字以内的下架原因',
    inputValidator: validateAdminHideReason,
    type: 'warning'
  })
  return normalizeAdminHideReason(value)
}
