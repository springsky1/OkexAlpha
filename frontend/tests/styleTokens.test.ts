import { describe, it, expect } from 'vitest'
import fs from 'node:fs'
import path from 'node:path'

/* 样式守门测试：把「设计令牌是唯一数值来源」这条约定变成可执行的断言。
   它不渲染组件，只做静态检查 + 对比度计算，跑得比浏览器快，也能进 CI。
   样式文件直接读磁盘（tests/node-shim.d.ts 提供了最小的 Node 类型声明）。 */

const styleDir = path.resolve(__dirname, '../src/styles')
const tokensCss = fs.readFileSync(path.join(styleDir, 'tokens.css'), 'utf8')
const globalCss = fs.readFileSync(path.join(styleDir, 'global.css'), 'utf8')

/** 抽出所有 --name: value; 声明（含 tokens.css 与 global.css 的别名层） */
function declarations(css: string): Map<string, string> {
  const out = new Map<string, string>()
  const re = /(--[a-z0-9-]+)\s*:\s*([^;]+);/gi
  let m: RegExpExecArray | null
  while ((m = re.exec(css))) out.set(m[1], m[2].trim())
  return out
}

/** 去掉注释，避免把注释里的色值算成硬编码 */
function stripComments(css: string): string {
  return css.replace(/\/\*[\s\S]*?\*\//g, '')
}

const HEX = /#[0-9a-fA-F]{3,8}\b/g

function hexToRgb(hex: string): [number, number, number] {
  let h = hex.replace('#', '')
  if (h.length === 3) h = h.split('').map((c) => c + c).join('')
  return [0, 2, 4].map((i) => parseInt(h.slice(i, i + 2), 16)) as [number, number, number]
}

function luminance(rgb: [number, number, number]): number {
  const [r, g, b] = rgb.map((v) => {
    const c = v / 255
    return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4)
  })
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

function contrast(a: string, b: string): number {
  const l1 = luminance(hexToRgb(a))
  const l2 = luminance(hexToRgb(b))
  const [hi, lo] = l1 > l2 ? [l1, l2] : [l2, l1]
  return (hi + 0.05) / (lo + 0.05)
}

describe('设计令牌层', () => {
  it('global.css 通过 @import 引入 tokens.css，且只有一处引入', () => {
    expect(globalCss).toMatch(/^@import\s+['"]\.\/tokens\.css['"];/)
    expect(globalCss.match(/tokens\.css/g)?.length).toBe(1)
  })

  it('提供颜色/间距/字号/圆角/阴影/断点六类令牌', () => {
    const decls = declarations(tokensCss)
    for (const prefix of ['--color-', '--space-', '--font-size-', '--radius-', '--shadow-', '--bp-']) {
      expect([...decls.keys()].some((k) => k.startsWith(prefix))).toBe(true)
    }
  })

  it('global.css 里不再出现硬编码色值（令牌文件除外）', () => {
    const offenders = stripComments(globalCss).match(HEX) ?? []
    expect(offenders).toEqual([])
  })

  it('global.css 引用的每个 var(--x) 都有定义，拼错会立刻失败', () => {
    const decls = new Set([...declarations(tokensCss).keys(), ...declarations(globalCss).keys()])
    const used = new Set([...stripComments(globalCss).matchAll(/var\(\s*(--[a-z0-9-]+)/gi)].map((m) => m[1]))
    const missing = [...used].filter((u) => !decls.has(u))
    expect(missing).toEqual([])
  })

  it('!important 只允许出现在隐藏工具类上', () => {
    const lines = stripComments(globalCss).split('\n').filter((l) => l.includes('!important'))
    expect(lines.length).toBeGreaterThan(0)
    for (const l of lines) expect(l).toMatch(/^\s*\[hidden\]|^\s*\.mode-block\.is-off/)
  })
})

describe('可访问性基线', () => {
  it('正文辅助色在页面底色/面板底/表头底上都达到 WCAG AA 4.5:1', () => {
    const muted = '#5b6879' // --color-text-muted 的落地值，改令牌时同步改这里
    for (const bg of ['#f4f6f9', '#ffffff', '#f7f9fc']) {
      expect(contrast(muted, bg)).toBeGreaterThanOrEqual(4.5)
    }
  })

  it('状态色三件套（前景/背景）达到 4.5:1', () => {
    const pairs: [string, string][] = [
      ['#0d7a45', '#e8f7ef'], // ok
      ['#8a6415', '#fdf6e3'], // warn
      ['#a72c2c', '#fdecec'], // danger
      ['#1f56c4', '#eef4ff'], // info
      ['#5f6b7d', '#f1f2f5'], // neutral
    ]
    for (const [fg, bg] of pairs) expect(contrast(fg, bg)).toBeGreaterThanOrEqual(4.5)
  })

  it('按钮、链接、表单控件都有 :focus-visible 焦点态', () => {
    for (const sel of ['.btn:focus-visible', '.tab:focus-visible', '.chip:focus-visible', 'a:focus-visible']) {
      expect(globalCss).toContain(sel)
    }
    expect(globalCss).toMatch(/input:focus-visible|select:focus-visible|textarea:focus-visible/)
  })

  it('尊重 prefers-reduced-motion', () => {
    expect(tokensCss + globalCss).toContain('prefers-reduced-motion')
  })
})
/* ---------- 组件层守门：内联间距、scoped 硬编码色、工具类定义 ---------- */
const srcDir = path.resolve(__dirname, '../src')
const vueFiles = fs.readdirSync(srcDir, { recursive: true }).filter((f) => f.endsWith('.vue'))
const vueSources = vueFiles.map((f) => [f, fs.readFileSync(path.join(srcDir, f), 'utf8')] as const)

describe('组件层样式守门', () => {
  it('模板里不再用 style="margin-*" 写死间距', () => {
    const offenders: string[] = []
    for (const [f, s] of vueSources) {
      const hits = s.match(/style="margin[^"]*"/g)
      if (hits) offenders.push(f + ': ' + hits.join(' '))
    }
    expect(offenders).toEqual([])
  })

  it('每个 u-mt-* / u-mb-* 工具类都在 global.css 里有定义', () => {
    const used = new Set<string>()
    for (const [, s] of vueSources) {
      for (const m of s.matchAll(/\bu-(?:mt|mb|mx|my)-\d+\b/g)) used.add(m[0])
    }
    expect(used.size).toBeGreaterThan(0)
    for (const cls of used) expect(globalCss).toContain('.' + cls + ' {')
  })

  it('scoped 样式块里没有硬编码色值', () => {
    const offenders: string[] = []
    for (const [f, s] of vueSources) {
      for (const block of s.match(/<style[^>]*>[\s\S]*?<\/style>/g) ?? []) {
        const hex = stripComments(block).match(HEX)
        if (hex) offenders.push(f + ': ' + hex.join(','))
      }
    }
    expect(offenders).toEqual([])
  })
})
