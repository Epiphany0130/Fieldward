import test from 'node:test'
import assert from 'node:assert/strict'
import * as phone from '../src/browserPhone.mjs'

test('single-frame lighting distinguishes dark, bright and a dark centre against a bright background', () => {
  assert.equal(typeof phone.classifyLighting,'function')
  const frame = (inside,outside) => {
    const rgba=new Uint8ClampedArray(32*24*4)
    for(let y=0;y<24;y++) for(let x=0;x<32;x++) {
      const pixel=(y*32+x)*4, value=x>=8&&x<24&&y>=6&&y<18 ? inside : outside
      rgba.set([value,value,value,255],pixel)
    }
    return rgba
  }
  assert.equal(phone.classifyLighting(frame(20,20)),'DARK')
  assert.equal(phone.classifyLighting(frame(240,240)),'BRIGHT')
  assert.equal(phone.classifyLighting(frame(55,180)),'BACKLIT')
  assert.equal(phone.classifyLighting(frame(120,120)),'EVEN')
})
