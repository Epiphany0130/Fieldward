const initialStatus = '请选择电话或视频，检查设备权限。'

/** Keeps late device permission results from reviving a stopped preview. */
export function createDevicePreview({ request, state, preview }) {
  let generation = 0, active, disposed = false
  function stop(status = initialStatus) {
    generation++
    active?.getTracks().forEach(track => track.stop())
    active = undefined
    if (!disposed) {
      preview(null)
      state({ busy: false, status })
    }
  }
  async function check(mode) {
    if (disposed) return
    stop()
    const current = generation
    state({ busy: true, status: initialStatus })
    try {
      const acquired = await request({ audio: true, video: mode === 'VIDEO' })
      if (disposed || current !== generation) {
        acquired.getTracks().forEach(track => track.stop())
        return
      }
      active = acquired
      preview(acquired)
      state({ busy: false, status: mode === 'VIDEO' ? '麦克风和摄像头已授权。' : '麦克风已授权。' })
    } catch {
      if (!disposed && current === generation) state({ busy: false, status: '无法使用设备，请检查浏览器权限和设备连接后重试。' })
    }
  }
  return { check, stop, dispose() { if (!disposed) { stop(); disposed = true } } }
}
