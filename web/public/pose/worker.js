// A dedicated worker owns the single image and discards all landmarks after classification.
self.onmessage=async ({data:image})=>{
  let detector, framing='UNASSESSED'
  try {
    const [{PoseLandmarker},{classifyFraming}]=await Promise.all([
      import('./vendor/vision_bundle.mjs'),import('./framing.mjs')])
    const base=new URL('./vendor/',self.location.href)
    const response=await fetch(new URL('pose_landmarker_lite.task',base),{mode:'same-origin',redirect:'error'})
    if (!response.ok) throw Error('unavailable model')
    const model=await response.arrayBuffer()
    const hash=new Uint8Array(await crypto.subtle.digest('SHA-256',model))
    const hex=Array.from(hash,b=>b.toString(16).padStart(2,'0')).join('')
    if (hex!=='59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a') throw Error('model integrity')
    detector=await PoseLandmarker.createFromOptions({
      wasmLoaderPath:new URL('vision_wasm_nosimd_internal.js',base).href,
      wasmBinaryPath:new URL('vision_wasm_nosimd_internal.wasm',base).href
    },{baseOptions:{modelAssetBuffer:new Uint8Array(model),delegate:'CPU'},runningMode:'IMAGE',
      numPoses:2,outputSegmentationMasks:false})
    framing=classifyFraming(detector.detect(image).landmarks,image.width,image.height)
  } catch { /* Unsupported WebGL, missing files or an unrecognized frame have the same public result. */ }
  finally { try { detector?.close() } finally { image.close(); self.postMessage(framing) } }
}
