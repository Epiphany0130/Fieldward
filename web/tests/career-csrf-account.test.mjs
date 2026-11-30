import { test } from 'node:test'
import assert from 'node:assert/strict'
import { api } from '../src/api.ts'

test('a delayed CSRF lookup preserves the initiating account in career mutation body', async () => {
  const original = globalThis.fetch
  let release
  let currentAccount = '1'
  let sent
  globalThis.fetch = async (url, options) => {
    if (url === '/api/auth/csrf') {
      await new Promise(resolve => { release = resolve })
      return new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: 'test' }), { status: 200 })
    }
    sent = { body: JSON.parse(options.body), cookieAccount: currentAccount }
    return new Response('{}', { status: 200 })
  }
  try {
    const owner = currentAccount
    const request = api('/career/exploration', 'POST', { accountId: owner })
    await Promise.resolve()
    currentAccount = '2'
    release()
    await request
    assert.deepEqual(sent, { body: { accountId: '1' }, cookieAccount: '2' })
    // CareerAccountBindingTest verifies that the backend rejects this mismatch.
  } finally { globalThis.fetch = original }
})
