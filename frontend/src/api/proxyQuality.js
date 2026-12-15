import request from './request'

export function checkProxyQuality(input) {
  return request.post('/proxy-quality/check', input, { timeout: 30000 })
}
