import { test } from 'node:test'
import assert from 'node:assert/strict'
import { JSDOM } from 'jsdom'

test('host keeps exact initial source, ignores delayed echoes, separates native epochs and commits DOM changes before freeze', async () => {
  const dom = new JSDOM('<!doctype html><body><nav id="tools" hidden></nav><main id="editor"></main></body>', { pretendToBeVisual: true, url: 'https://appassets.androidplatform.net/assets/note-editor/index.html' })
  for (const key of ['window', 'document', 'navigator', 'HTMLElement', 'Node', 'MutationObserver', 'DOMParser', 'getComputedStyle']) {
    Object.defineProperty(globalThis, key, { configurable: true, value: dom.window[key] })
  }
  globalThis.requestAnimationFrame = dom.window.requestAnimationFrame.bind(dom.window)
  globalThis.cancelAnimationFrame = dom.window.cancelAnimationFrame.bind(dom.window)
  globalThis.ResizeObserver = class { observe() {} }
  const messages = []
  window.PimNoteBridge = { postMessage: raw => messages.push(JSON.parse(raw)) }
  await import('../src/main.mjs')
  assert.equal(messages[0].type, 'ready')
  const config = { session: 'one', epoch: 0, sequence: 0, text: '原文  \n第二行\n', enabled: true, frozen: false, theme: {} }
  window.PimEditor.configure(config)
  const snapshot = (freeze = false) => JSON.parse(window.PimEditor.snapshot(true, freeze))
  const beforeThemeSwitch = snapshot().text
  window.PimEditor.configure({ ...config, text: beforeThemeSwitch, theme: { 'color-scheme': 'dark', text: '#ffffff' } })
  assert.equal(document.documentElement.style.colorScheme, 'dark')
  assert.equal(snapshot().text, beforeThemeSwitch, 'theme-only reconfigure must not replace editor content')
  window.PimEditor.configure({ ...config, text: beforeThemeSwitch, theme: { 'color-scheme': 'light', text: '#111111' } })
  assert.equal(document.documentElement.style.colorScheme, 'light')
  assert.equal(snapshot().text, beforeThemeSwitch, 'returning to light must keep the same editor content')
  assert.equal(snapshot().text, config.text)
  assert.equal(messages.filter(item => item.type === 'snapshot').length, 0)
  document.querySelector('.tiptap').innerHTML = '<p>快速输入一</p>'
  const first = snapshot()
  assert.equal(first.text, '快速输入一')
  assert.ok(first.sequence > 0)
  document.querySelector('.tiptap').innerHTML = '<p>快速输入二</p>'
  const latest = snapshot()
  window.PimEditor.configure({ ...config, sequence: first.sequence, text: first.text })
  assert.equal(snapshot().text, latest.text, 'an old native echo must not overwrite a newer local transaction')
  window.PimEditor.configure({ ...config, epoch: 1, text: '**材料插入后**' })
  assert.equal(snapshot().epoch, 1)
  assert.equal(snapshot().text, '**材料插入后**')
  window.PimEditor.configure({ ...config, text: '旧版本' })
  assert.equal(snapshot().text, '**材料插入后**')
  snapshot(true)
  assert.equal(document.querySelector('.tiptap').getAttribute('contenteditable'), 'false')
  window.PimEditor.configure({ ...config, epoch: 1, text: '**材料插入后**' })
  assert.equal(document.querySelector('.tiptap').getAttribute('contenteditable'), 'true')
  assert.throws(() => window.PimEditor.configure({ ...config, session: 'another' }), /Wrong editor session/)
  document.querySelector('.tiptap').innerHTML = '<p>下一帧之前的输入</p>'
  snapshot()
  window.PimEditor.configure({ ...config, epoch: 2, text: '**原生新版本**' })
  const beforeFrame = messages.length
  await new Promise(resolve => window.requestAnimationFrame(resolve))
  const frameSnapshots = messages.slice(beforeFrame).filter(message => message.type === 'snapshot')
  assert.equal(frameSnapshots.length, 1, 'layout publication is coalesced into one frame')
  assert.equal(frameSnapshots[0].epoch, 2)
  assert.equal(frameSnapshots[0].text, '**原生新版本**', 'a deferred geometry snapshot must not replay an old input epoch')
  dom.window.close()
})
