import { getTabAuthKey } from './auth.js'

const CALLBACK_FIELDS = ['code', 'state', 'scope', 'error', 'error_description', 'error_uri', 'authuser', 'prompt', 'hd']
let pendingCallback = null

export function getGmailConnectionKey() {
  return getTabAuthKey('gmail')
}

// 在路由读取地址之前清除授权参数，避免把它们带到登录跳转或浏览器历史。
export function captureGmailCallback() {
  const url = new URL(window.location.href)
  const params = url.searchParams
  if (!/^\/mail-reader\/?$/.test(url.pathname) || !CALLBACK_FIELDS.some((field) => params.has(field))) return

  const connectionKey = getGmailConnectionKey()
  if (connectionKey) {
    pendingCallback = {
      connectionKey,
      error: params.get('error'),
      code: params.get('code'),
      state: params.get('state')
    }
  }
  for (const field of CALLBACK_FIELDS) params.delete(field)
  window.history.replaceState(window.history.state, '', url)
}

export function takeGmailCallback(connectionKey) {
  const callback = pendingCallback
  pendingCallback = null
  return callback?.connectionKey === connectionKey ? callback : null
}

export function readGmailConnection(key) {
  try {
    return key ? parseGmailConnection(JSON.parse(sessionStorage.getItem(key))) : null
  } catch {
    return null
  }
}

export function writeGmailConnection(key, connection) {
  if (!key) return
  try {
    if (connection) sessionStorage.setItem(key, JSON.stringify(connection))
    else sessionStorage.removeItem(key)
  } catch {
    // 标签页存储不可用时，本次授权可继续在当前页面使用。
  }
}

export function parseGmailConnection(data) {
  if (!data || typeof data.connectionId !== 'string' || !data.connectionId ||
      typeof data.email !== 'string' || !data.email ||
      typeof data.expiresAt !== 'string' || !Number.isFinite(Date.parse(data.expiresAt))) return null

  const { connectionId, email, expiresAt } = data
  return { connectionId, email, expiresAt }
}
