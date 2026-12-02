// Same-origin adapter for the local experiment; it does not enable realtime.
export function javaHttp(fetcher = fetch, timeoutMs = 10000) {
  async function request(path, method, data) {
    if (typeof path !== 'string' || !/^\/api\/realtime(?:\/[a-z0-9-]+){0,3}(?:\?[a-zA-Z0-9%=&_-]+)?$/i.test(path)) throw Error('invalid realtime path')
    const signal = AbortSignal.timeout(timeoutMs)
    const headers = new Headers({Accept:'application/json'})
    if (method !== 'GET') {
      const csrfResponse = await fetcher('/api/auth/csrf', {method:'GET',credentials:'same-origin',cache:'no-store',redirect:'error',signal})
      if (!csrfResponse.ok) throw Error('authentication unavailable')
      const csrf = await csrfResponse.json()
      if (typeof csrf.headerName !== 'string' || typeof csrf.token !== 'string' || !csrf.token) throw Error('invalid csrf token')
      headers.set(csrf.headerName, csrf.token)
    }
    const body = data === undefined ? undefined : JSON.stringify(data)
    if (body !== undefined) headers.set('Content-Type','application/json')
    const response = await fetcher(path,{method,headers,body,credentials:'same-origin',cache:'no-store',redirect:'error',signal})
    if (!response.ok) {
      const error = Error('Java realtime request failed')
      if (response.status === 409 && (await response.json().catch(() => null))?.code === 'DIAGNOSIS_RESERVATION_HELD')
        error.code = 'DIAGNOSIS_RESERVATION_HELD'
      throw error
    }
    if (response.status === 204 || (method==='POST' && /^\/api\/realtime\/diagnosis-intents\/[a-f0-9-]+\/cancel$/i.test(path))) return undefined
    return response.json()
  }
  return {post:(path,data)=>request(path,'POST',data),get:path=>request(path,'GET')}
}
