function formatTimeToMinute(value, includeYear) {
  if (!value) return ''
  return new Date(value).toLocaleString('zh-CN', {
    ...(includeYear ? { year: 'numeric' } : {}),
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

export function formatActivityTime(value) {
  return formatTimeToMinute(value, false)
}

export function formatHistoryTime(value) {
  return formatTimeToMinute(value, true)
}

export function formatDate(value, format = 'full') {
  if (!value) return '-'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return String(value)
  const year = date.getFullYear()
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')
  if (format === 'date') {
    return `${year}-${month}-${day}`
  }
  const hours = String(date.getHours()).padStart(2, '0')
  const minutes = String(date.getMinutes()).padStart(2, '0')
  const seconds = String(date.getSeconds()).padStart(2, '0')
  return `${year}-${month}-${day} ${hours}:${minutes}:${seconds}`
}
