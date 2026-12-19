export const proxyFields = [
  { key: 'host', label: 'IP / 域名' },
  { key: 'port', label: '端口' },
  { key: 'username', label: '账号' },
  { key: 'password', label: '密码' }
]

export const proxyProtocols = ['http', 'https', 'socks4', 'socks4a', 'socks5', 'socks5h']
export const defaultProxyOrder = proxyFields.map(({ key }) => key)

function validateProxy(proxy, requireCredentials) {
  const { host, port, protocol, username, password } = proxy
  if (!proxyProtocols.includes(protocol)) throw new Error('协议应为 HTTP、HTTPS 或 SOCKS')
  if (!host || /[\s/@?#%\\\[\]]/.test(host)) throw new Error('IP 或域名无效')
  const ipv6 = host.includes(':')
  const validHostname = /^[a-z0-9](?:[a-z0-9.-]*[a-z0-9.])?$/i.test(host)
  if (!ipv6 && !validHostname) throw new Error('IP 或域名无效')
  if (/^[\d.]+$/.test(host)) {
    const octets = host.split('.')
    if (octets.length !== 4 || octets.some((octet) => !/^(0|[1-9]\d{0,2})$/.test(octet) || Number(octet) > 255)) {
      throw new Error('IPv4 地址无效')
    }
  }
  try {
    new URL(`http://${ipv6 ? '[' + host + ']' : host}`)
  } catch {
    throw new Error('IP 或域名无效')
  }
  if (!/^\d{1,5}$/.test(port) || +port < 1 || +port > 65535) {
    throw new Error('端口应在 1–65535 之间')
  }
  if (requireCredentials && !username && password) throw new Error('设置密码时需要填写账号')
  if (/[\u0000-\u001f\u007f]/.test(username + password)) throw new Error('账号或密码含控制字符')
  return { ...proxy, port: Number(port) }
}

function splitFields(value, order, separator) {
  if (separator !== ':' && separator !== '：') return value.split(separator)

  // 使用冒号时，[IPv6] 内部的冒号属于地址。
  const parts = []
  let rest = value
  for (const field of order.slice(0, -1)) {
    const ipv6 = field === 'host' && rest.startsWith('[')
    const offset = ipv6 ? rest.indexOf(']') + 1 : 0
    const boundary = rest.indexOf(separator, offset)
    if (boundary === -1) return [...parts, rest]
    parts.push(rest.slice(0, boundary))
    rest = rest.slice(boundary + separator.length)
  }
  const lastField = order.at(-1)
  if (lastField === 'host' && /^\[[^\]]+\]$/.test(rest)) return [...parts, rest]
  return [...parts, ...rest.split(separator)]
}

export function parseProxy(line, {
  style = 'auto',
  order = defaultProxyOrder,
  separator = ':',
  protocol = 'http'
} = {}) {
  const scheme = /^([a-z][a-z\d+.-]*):\/\//i.exec(line)
  const body = line.slice(scheme?.[0].length ?? 0)
  const selectedProtocol = (scheme?.[1] ?? protocol).toLowerCase()
  const at = body.lastIndexOf('@')
  const address = (at === -1 ? body : body.slice(at + 1)).trim()
  const endpoint = /^(\[[^\]]+\]|[^:@\s]+):(\d+)$/.exec(address)
  const fields = style === 'url' ? [] : splitFields(body, order, separator)
  let fieldsError
  if (fields.length === 4) {
    const proxy = Object.fromEntries(order.map((key, index) => [key, fields[index]]))
    proxy.host = proxy.host.trim().replace(/^\[(.*)\]$/, '$1')
    proxy.port = proxy.port.trim()
    try {
      return validateProxy({ ...proxy, protocol: selectedProtocol }, true)
    } catch (error) {
      fieldsError = error
    }
  }

  const unambiguousAuth = at === -1 || /^[^:@]+:[^:@]*$/.test(body.slice(0, at))
  const useUrl = style === 'url' || (style === 'auto' && endpoint && unambiguousAuth)

  if (useUrl) {
    if (!endpoint) throw new Error('链接地址应为 IP:端口，IPv6 地址请加方括号')
    let username = ''
    let password = ''
    if (at !== -1) {
      const auth = body.slice(0, at)
      const colon = auth.indexOf(':')
      if (colon < 1) throw new Error('链接认证应为 账号:密码@IP:端口')
      try {
        username = decodeURIComponent(auth.slice(0, colon))
        password = decodeURIComponent(auth.slice(colon + 1))
      } catch {
        throw new Error('链接中的账号或密码含无效的百分号编码')
      }
    }
    return validateProxy({
      protocol: selectedProtocol,
      host: endpoint[1].replace(/^\[(.*)\]$/, '$1'),
      port: endpoint[2],
      username,
      password
    }, false)
  }

  throw fieldsError ?? new Error('按所选分隔符应拆出 4 个字段')
}

export function formatProxy(proxy, {
  style = 'url', order = defaultProxyOrder, separator = ':', includeProtocol = false
} = {}) {
  const host = proxy.host.includes(':') ? `[${proxy.host}]` : proxy.host
  const prefix = `${proxy.protocol}://`
  if (style === 'url') {
    const auth = proxy.username
      ? `${encodeURIComponent(proxy.username)}:${encodeURIComponent(proxy.password)}@`
      : ''
    return `${prefix}${auth}${host}:${proxy.port}`
  }
  if (proxy.username.includes(separator) || proxy.password.includes(separator)) {
    throw new Error('账号或密码含目标分隔符，请更换分隔符')
  }
  const fields = { ...proxy, host }
  return (includeProtocol ? prefix : '') + order.map((key) => fields[key]).join(separator)
}
