import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'
import * as Vue from 'vue'
import { browserDiagnosis } from '../src/localDiagnosis.mjs'

import * as signal from '../src/sessionSignal.mjs'

function appSession(api) {
  const source = readFileSync(new URL('../src/session.ts', import.meta.url),'utf8')
  const compiled = ts.transpileModule(source, {compilerOptions:{module:ts.ModuleKind.CommonJS}})
  const module = {exports:{}}
  const load = name => name === 'vue' ? Vue : name === './api' ? {api} : signal
  new Function('require','module','exports',compiled.outputText)(load,module,module.exports)
  return module.exports
}

test('successful app login and logout each invalidate another tab, failed login does not', async () => {
  const session = appSession(async path => path.endsWith('login') ? {id:'7'} : undefined)
  let invalidated = 0
  const connectTab = () => browserDiagnosis({port:1234,getAccount:()=>'5',onState(){},
    onInvalidated:() => { invalidated++ }})
  let tab = connectTab()
  try {
    await session.signIn('synthetic','password')
    await new Promise(resolve => setTimeout(resolve,30))
    assert.equal(invalidated,1)
    tab.dispose()
    tab = connectTab()
    await assert.rejects(appSession(async () => {throw Error('denied')}).signIn('bad','bad'))
    await new Promise(resolve => setTimeout(resolve,20))
    assert.equal(invalidated,1)
    await session.signOut()
    await new Promise(resolve => setTimeout(resolve,30))
    assert.equal(invalidated,2)
  } finally { tab.dispose?.() }
})

test('stale verification after remote login cannot start a financial or device operation', async () => {
  let release, reads = 0, mutations = 0
  const original = globalThis.fetch
  globalThis.fetch = async () => { mutations++; return new Response(null,{status:403}) }
  const session = appSession(async () => ({id:'2'}))
  const tab = browserDiagnosis({port:1234,getAccount:()=>'1',onState(){},onInvalidated(){},
    verifyAccount:() => {reads++;return new Promise(resolve => {release=resolve})}})
  try {
    const starting = tab.start('java-backend')
    assert.equal(reads,1)
    await session.signIn('synthetic','password')
    await new Promise(resolve => setTimeout(resolve,30))
    release('1')
    await starting
    assert.equal(mutations,0)
  } finally { tab.dispose?.(); globalThis.fetch=original }
})
