export const DOMAIN = '@astrogate.sbs'
export const GIB = 1024 ** 3
export const MAX_BATCH = 50
export const TAG_HINT = '带 + 的地址需要预先配置投递映射，未映射的标签无法新建。'

export type Mailbox = {
  address: string
  state: 'active' | 'disabled' | 'deleted'
  quotaBytes: number
  starred: boolean
  groupName: string | null
}
export type Action = 'create' | 'enable' | 'disable' | 'delete' | 'restore' | 'password' | 'quota'
export type Item = {address: string; password?: string; quotaBytes?: number}

export function addressOf(input: string): string {
  const address = input.trim().toLowerCase()
  if (address.includes('@') && !address.endsWith(DOMAIN)) {
    throw new Error('只支持 ' + DOMAIN + ' 域名。')
  }
  const local = address.endsWith(DOMAIN) ? address.slice(0, -DOMAIN.length) : address
  if (!/^[a-z0-9][a-z0-9._+-]{0,63}$/.test(local) || local.includes('..') || local.endsWith('.')) {
    throw new Error('账号限 1–64 位，以英文字母或数字开头，可含 . _ - +，点不能连续或放在末尾。')
  }
  return local + DOMAIN
}

export function checkPassword(password: string): string {
  if (!password.trim() || [...password].length < 8 || new TextEncoder().encode(password).length > 72 ||
      /\p{Cc}/u.test(password)) {
    throw new Error('密码至少 8 个字符，UTF-8 编码最多 72 字节，不能全为空白或含控制字符。')
  }
  return password
}

export function quotaInBytes(gib: string | number): number {
  const bytes = Math.round(Number(gib) * GIB)
  if (!Number.isSafeInteger(bytes) || bytes < GIB / 1024 || bytes > 1024 * GIB) {
    throw new Error('配额需在 1 MiB（0.0009765625 GiB）到 1024 GiB 之间。')
  }
  return bytes
}

// Passwords may contain punctuation or spaces. Only consume the first delimiter.
export function parseBatch(text: string, quotaBytes: number): Item[] {
  const items: Item[] = []
  const seen = new Set<string>()
  for (const [index, line] of text.split(/\r\n?|\n/).entries()) {
    if (!line.trim()) continue
    if (items.length === MAX_BATCH) throw new Error('每次最多添加 50 个邮箱，请分批提交。')
    const prefix = '第 ' + (index + 1) + ' 行'
    const parts = line.trimStart().match(/^([^\s,，]+)(?:\t|[,，]| +)(.*)$/)
    if (!parts) throw new Error(prefix + '缺少账号或密码，请用制表符、空格或逗号分隔。')
    try {
      const address = addressOf(parts[1])
      if (seen.has(address)) throw new Error('账号重复。')
      seen.add(address)
      items.push({address, password: checkPassword(parts[2]), quotaBytes})
    } catch (error) {
      // Never echo a source line, even when it is malformed.
      throw new Error(prefix + '：' + (error instanceof Error ? error.message : '格式错误。'))
    }
  }
  if (!items.length) throw new Error('请先粘贴账号和密码。')
  return items
}
