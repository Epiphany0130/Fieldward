// Local demonstration controller; the caller must notify account changes.
export function createDiagnosisDemo({start,onStatus}) {
  let account, generation=0, controller, connection
  const unresolved=new Set(), pending=new Set()
  const warning='积分预留状态未确认，请先核实后再试。'
  function stop() {
    generation++
    controller?.abort(); controller=undefined
    connection?.stop(); connection=undefined
    onStatus('已断开')
  }
  function setAccount(value) { if (value!==account) { stop(); account=value } }
  async function begin(options) {
    setAccount(options.accountId)
    if (unresolved.has(account) || pending.has(account)) { onStatus(warning); return }
    stop()
    const epoch=generation, currentAccount=account
    const current=new AbortController(); controller=current
    pending.add(currentAccount)
    onStatus('连接中')
    try {
      const result=await start({...options,signal:current.signal,isCurrent:()=>generation===epoch && account===currentAccount})
      if (generation!==epoch || current.signal.aborted) { result.stop(); return }
      connection=result; onStatus('已连接')
    } catch (error) {
      if (error?.compensation==='unconfirmed') unresolved.add(currentAccount)
      if (generation===epoch) onStatus(unresolved.has(currentAccount) ? warning : '连接失败，请重试。')
    } finally { pending.delete(currentAccount) }
  }
  return {start:begin,setAccount,stop}
}
