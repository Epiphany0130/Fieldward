import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { parse, compileScript } from '@vue/compiler-sfc'
import { compile } from '@vue/compiler-dom'
import * as Vue from 'vue'
import * as VueRouter from 'vue-router'
const { createRouter, createMemoryHistory } = VueRouter
import ts from 'typescript'

test('actual App remounts routed view on account change and stale view stays detached', async () => {
  const source = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  const { descriptor } = parse(source)
  const script = compileScript(descriptor, { id: 'app-test', inlineTemplate: false })
  const compiled = ts.transpileModule(script.content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } })
  const account = Vue.ref({ id: '1', displayName: 'First', role: 'STUDENT' })
  const require = createRequire(import.meta.url)
  const module = { exports: {} }
  const imports = name => name === 'vue-router' ? VueRouter : name === 'vue' ? Vue : name === './session' ? { account, signOut() {} } : name === './api' ? { errorMessage: String } : name === './resumeDraft' ? { confirmDiscardDraft: () => true } : name === './style.css' ? {} : require(name)
  new Function('require', 'module', 'exports', compiled.outputText)(imports, module, module.exports)
  const App = module.exports.default
  App.render = new Function('Vue', compile(descriptor.template.content, { mode: 'function', prefixIdentifiers: true, bindingMetadata: script.bindings }).code)(Vue)
  let mounts = 0, unmounts = 0, resolveOld
  const old = new Promise(resolve => { resolveOld = resolve })
  const view = Vue.defineComponent({ setup() { const id=account.value.id; mounts++; const value=Vue.ref(id); if(id==='1') old.then(() => value.value='stale'); return () => Vue.h('p', value.value) }, unmounted() { unmounts++ } })
  const router = createRouter({ history: createMemoryHistory(), routes: [
    { path: '/', name: 'jobs', component: view },
    { path: '/workspace', name: 'workspace', component: view },
    { path: '/resume/edit', name: 'resume-draft', component: view },
    { path: '/workspace/interview', name: 'interview-setup', component: view },
  ] })
  const renderer = Vue.createRenderer({
    createElement: type => ({ type, children: [], props: {} }), createText: text => ({ text }), createComment: text => ({ text }),
    setText: (node, text) => { node.text = text }, setElementText: (node, text) => { node.text = text },
    parentNode: node => node.parent, nextSibling: () => null, patchProp: (node, key, prev, next) => { node.props[key] = next },
    insert: (node, parent) => { node.parent = parent; (parent.children ||= []).push(node) },
    remove: node => { if (node.parent) node.parent.children = node.parent.children.filter(child => child !== node) },
  })
  await router.push('/'); await router.isReady()
  const root = { children: [] }; const app = renderer.createApp(App); app.use(router); app.mount(root)
  await Vue.nextTick(); assert.equal(mounts, 1)
  account.value = { id: '2', displayName: 'Second', role: 'STUDENT' }
  await Vue.nextTick(); assert.equal(mounts, 2); assert.equal(unmounts, 1)
  resolveOld(); await Promise.resolve(); await Vue.nextTick()
  const visible = node => [node.text ?? '', ...(node.children ?? []).flatMap(visible)]; assert.ok(!visible(root).includes('stale')); assert.ok(visible(root).includes('2'))
  app.unmount()
})
