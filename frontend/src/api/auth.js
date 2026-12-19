// 登录态：token / 用户名 存 localStorage
const TOKEN_KEY = 'sharp:token'
const USER_KEY = 'sharp:username'
const SESSION_KEY = 'sharp:auth-session'
const TAB_AUTH_PREFIX = 'sharp:auth-tab:'

export function getToken() {
  return localStorage.getItem(TOKEN_KEY) || ''
}
export function getUsername() {
  return localStorage.getItem(USER_KEY) || ''
}
export function setAuth(token, username) {
  clearAuthSession()
  localStorage.setItem(TOKEN_KEY, token)
  localStorage.setItem(USER_KEY, username || '')
}
export function clearAuth() {
  clearAuthSession()
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
}
export function isLoggedIn() {
  return !!getToken()
}

export function getTabAuthKey(name) {
  if (!isLoggedIn()) return ''
  let sessionId = localStorage.getItem(SESSION_KEY)
  if (!sessionId) {
    const words = crypto.getRandomValues(new Uint32Array(4))
    sessionId = Array.from(words, (word) => word.toString(16)).join('-')
    localStorage.setItem(SESSION_KEY, sessionId)
  }
  return `${TAB_AUTH_PREFIX}${sessionId}:${name}`
}

function clearAuthSession() {
  const sessionId = localStorage.getItem(SESSION_KEY)
  if (!sessionId) return
  try {
    const prefix = `${TAB_AUTH_PREFIX}${sessionId}:`
    for (const key of Object.keys(sessionStorage)) {
      if (key.startsWith(prefix)) sessionStorage.removeItem(key)
    }
  } catch {
    // 浏览器禁用标签页存储时，仍可清除登录状态。
  }
  localStorage.removeItem(SESSION_KEY)
}
