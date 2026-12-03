import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'

test('public home restores each role and students can enter ordinary diagnosis', async () => {
  const source = readFileSync(new URL('../src/router.ts', import.meta.url),'utf8')
  const compiled = ts.transpileModule(source, {compilerOptions:{module:ts.ModuleKind.CommonJS}})
  const module = {exports:{}}
  const account = {value:{role:"STUDENT"}}
  let routes, guard
  const load = name => {
    if (name === 'vue-router') return {
      createWebHistory(){}, createRouter(options){routes = options.routes; return {beforeEach(fn){guard=fn},afterEach(){}}}
    }
    if (name === './diagnosisConfig') return {diagnosisPort:undefined}
    if (name === './session') return {account,restoreSession:async () => {}}
    if (name.endsWith('.vue')) return {default:name}
    throw Error(name)
  }
  new Function('require','module','exports',compiled.outputText)(load,module,module.exports)
  const home = routes.find(route => route.path === '/')
  assert.equal(home.name, 'home')
  assert.deepEqual(await guard(home), {name:'workspace'})
  account.value = {role:'ADMIN'}
  assert.deepEqual(await guard(home), {name:'admin-users'})
  account.value = null
  assert.equal(await guard(home), true)
  assert.match((await home.component()).default, /HomeView/)
  account.value = {role:'STUDENT'}
  const diagnosis = routes.find(route => route.path === '/workspace/diagnosis')
  assert.ok(diagnosis)
  assert.equal(await guard(diagnosis),true)
  assert.match((await diagnosis.component()).default,/StudentDiagnosisView/)
})
