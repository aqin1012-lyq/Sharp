import request from './request'

export function fetchMail(data) {
  if (data.provider === 'gmail' && data.authMode !== 'google') {
    return request.post('/mail/fetch', data, {
      timeout: 90000,
      timeoutErrorMessage: '读取 Gmail 邮件超时。请先选择「收件箱」，减少条数后重试。'
    })
  }
  return request.post('/mail/fetch', data, { timeout: 60000 })
}

export function authorizeGmail() {
  return request.post('/mail/gmail/authorize')
}

export function completeGmailAuthorization(data) {
  return request.post('/mail/gmail/complete', data, { timeout: 40000 })
}

export function disconnectGmail(connectionId) {
  return request.post('/mail/gmail/disconnect', { connectionId })
}

export function listSavedGmailAccounts(keyword) {
  return request.get('/mail/gmail/accounts', { params: { keyword: keyword || undefined } })
}

export function getSavedGmailConnection(accountId) {
  return request.get(`/mail/gmail/accounts/${accountId}/connection`)
}

export function verifySavedGmailConnection(accountId, appPassword) {
  return request.post(`/mail/gmail/accounts/${accountId}/connection`, { appPassword }, {
    timeout: 90000,
    timeoutErrorMessage: '验证 Gmail 连接超时。请检查到 Gmail 的网络连接后重试。'
  })
}

export function disconnectSavedGmailAccount(accountId) {
  return request.delete(`/mail/gmail/accounts/${accountId}/connection`)
}
