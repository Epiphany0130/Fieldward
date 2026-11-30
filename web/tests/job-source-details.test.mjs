import test from 'node:test'
import assert from 'node:assert/strict'
import { sourceDetails } from '../src/jobSourceDetails.mjs'

test('shows structured source locations and compensation, or asks for verification', () => {
  assert.deepEqual(sourceDetails('lever-veeva', 'Location: 杭州\nLocation: 苏州\nCompensation: USD 100 - 200 yearly\n\nText'), {
    locations: '杭州、苏州', compensation: 'USD 100 - 200 yearly'
  })
  assert.deepEqual(sourceDetails('lever-veeva', 'Description without structured data'), {
    locations: '来源未提供，请核对原始职位', compensation: '来源未提供结构化薪酬，请核对原始职位'
  })
  assert.match(sourceDetails('other', 'Location: Not trusted').locations, /核对/)
})

test('shows source country when detailed location is missing', () => {
  assert.equal(sourceDetails('lever-veeva', 'country: CN\n\nDescription').locations, 'CN')
})
