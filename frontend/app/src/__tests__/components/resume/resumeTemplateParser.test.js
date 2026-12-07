import { describe, expect, it } from 'vitest'
import { buildResumeTemplateModel } from '@/components/resume/resumeTemplateParser'

function parseBlocks(section, line) {
  return buildResumeTemplateModel([section, line].join('\n')).sections[0].blocks
}

describe('简历经历行解析', () => {
  const date = '2019.09-2023.06'

  it.each(['博士', '硕士', '研究生', '本科', '专科', '大专', '中专', '高中', '大一', '大二', '大三', '大四', '在读', '应届'])(
    '识别有空格或连写的教育经历中的“%s”',
    (level) => {
      for (const line of [
        `示例大学 软件工程专业 ${level}（${date}）`,
        `示例大学软件工程专业${level}(${date})`,
      ]) {
        const [block] = parseBlocks('教育经历', line)
        expect(block.rowKind).toBe('education')
        expect(block.items.map(item => item.value)).toEqual(['示例大学', '软件工程专业', level, date])
      }
    },
  )

  it.each([
    ['教育背景', `示例   大学 | 软件工程 | 本科 | ${date}`, ['示例 大学', '软件工程', '本科', date]],
    ['工作经历', `示例   公司 | 高级   工程师 | ${date}`, ['示例 公司', '高级 工程师', date]],
    ['工作经历', `示例   公司   工程师 (${date})`, ['示例 公司', '工程师', date]],
    ['项目经历', `编辑器 (${date})`, ['编辑器', '', date]],
    ['项目经历', `示例项目 | 岗位   名称 | (${date}):说明`, ['岗位 名称', '', `(${date})`]],
    ['工作经历', `示例公司 | (${date}):说明 2023.07-现在`, ['示例公司', '', '2023.07-现在']],
  ])('%s 的行“%s”保留原来的列与日期', (section, line, expected) => {
    const blocks = parseBlocks(section, line)
    expect(blocks).toHaveLength(1)
    expect(blocks[0].items.map(item => item.value)).toEqual(expected)
  })

  it('无岗位的工作经历保留原文', () => {
    expect(parseBlocks('工作经历', `编辑器 (${date})`)).toMatchObject([
      { type: 'text', variant: '', html: `<p>编辑器 (${date})</p>` },
    ])
  })

  it('项目分号先于行尾日期处理', () => {
    expect(parseBlocks('项目经历', `设计;开发 (${date})`)).toMatchObject([
      { type: 'text', variant: 'bullet', html: '<p>设计</p>' },
      { type: 'text', variant: 'bullet', html: `<p>开发 (${date})</p>` },
    ])
  })
})
