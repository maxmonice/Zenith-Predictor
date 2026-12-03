import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync, existsSync } from 'node:fs'
import { dirname, join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const norm = (p: string) => p.replace(/\\/g, '/').replace(/^\.\//, '')

// Removes // and /* */ comments (outside strings) and trailing commas.
function parseJsonc(text: string): { files?: string[] } {
  let out = ''
  let i = 0
  while (i < text.length) {
    const c = text[i]
    if (c === '"') {
      let j = i + 1
      while (text[j] !== '"') j += text[j] === '\\' ? 2 : 1
      out += text.slice(i, j + 1)
      i = j + 1
    } else if (c === '/' && text[i + 1] === '/') {
      while (i < text.length && text[i] !== '\n') i++
    } else if (c === '/' && text[i + 1] === '*') {
      i = text.indexOf('*/', i + 2) + 2
    } else {
      out += c
      i++
    }
  }
  return JSON.parse(out.replace(/,(\s*[}\]])/g, '$1'))
}

function listed(config: string): string[] {
  const { files } = parseJsonc(readFileSync(join(root, config), 'utf8'))
  assert.ok(Array.isArray(files), `${config} has no "files" array`)
  return files.map(norm)
}

function walk(dir: string): string[] {
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
    e.isDirectory() ? walk(join(dir, e.name)) : /\.tsx?$/.test(e.name) ? [norm(relative(root, join(dir, e.name)))] : [],
  )
}

test('tsconfig.app.json files matches every src .ts/.tsx file', () => {
  const files = listed('tsconfig.app.json').map((f) => norm(f))
  const src = walk(join(root, 'src'))
  const missing = src.filter((f) => !files.includes(f))
  const stale = files.filter((f) => !existsSync(join(root, f)))
  assert.deepEqual(missing, [], `source files missing from tsconfig.app.json "files": ${missing.join(', ')}`)
  assert.deepEqual(stale, [], `tsconfig.app.json "files" entries that no longer exist: ${stale.join(', ')}`)
})

test('tsconfig.node.json lists vite.config.ts', () => {
  assert.ok(listed('tsconfig.node.json').includes('vite.config.ts'), 'vite.config.ts missing from tsconfig.node.json "files"')
})
