const framingCodes=new Set(['FRAMED','EDGE','TILTED','UNASSESSED'])

export async function assessSnapshot(image,signal,makeWorker=()=>new Worker('/pose/worker.js'),timeoutMs=5500) {
  let worker,timer,cancel
  try {
    if (signal.aborted) return 'UNASSESSED'
    worker=makeWorker()
    return await new Promise(resolve=>{
      cancel=()=>resolve('UNASSESSED')
      signal.addEventListener('abort',cancel,{once:true})
      worker.onerror=cancel
      worker.onmessage=({data})=>resolve(framingCodes.has(data)?data:'UNASSESSED')
      timer=setTimeout(cancel,timeoutMs)
      worker.postMessage(image,[image])
    })
  } catch { return 'UNASSESSED' }
  finally {
    if (cancel) signal.removeEventListener('abort',cancel)
    clearTimeout(timer)
    worker?.terminate()
    image.close()
  }
}
