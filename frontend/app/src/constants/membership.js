export function getPlanNameCn(planName) {
  const nameMap = {
    'Monthly VIP': '月度会员',
    'Quarterly VIP': '季度会员',
    'Yearly VIP': '年度会员'
  }

  return nameMap[planName] || planName
}
