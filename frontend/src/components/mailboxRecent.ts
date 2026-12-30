import { computed, ref, shallowRef, watch } from 'vue'
import { api } from '../api'
import { safeSummary, type Recent, type Summary } from './readerData'

type Preview = Summary | 'hidden' | null
type Page = Record<string, Preview>

function preview(mail: Summary | null): Preview {
  if (mail === null) return null
  if (mail?.protected !== false) return 'hidden'
  const {id, sender, subject, receivedAt, unread} = mail
  if (typeof sender !== 'string' || typeof subject !== 'string' || !id ||
      !Number.isFinite(receivedAt) || typeof unread !== 'boolean') return 'hidden'
  const safe = safeSummary(mail)
  return safe.protected ? 'hidden' : safe
}

export function relativeTime(epoch: number) {
  const minutes = Math.max(0, Math.floor((Date.now() - epoch) / 60000))
  if (minutes < 1) return '刚刚'
  if (minutes < 60) return minutes + ' 分钟前'
  if (minutes < 1440) return Math.floor(minutes / 60) + ' 小时前'
  if (minutes < 10080) return Math.floor(minutes / 1440) + ' 天前'
  return new Date(epoch).toLocaleDateString('zh-CN')
}

async function request(addresses: string[]) {
  const response = await api<{items: Recent[]}>('/console/recent', 'POST', {addresses})
  const remaining = new Set(addresses)
  const page: Page = {}
  for (const entry of response.items) {
    if (!remaining.delete(entry.address) || entry.latest === undefined) throw new Error('邮箱摘要不一致')
    page[entry.address] = preview(entry.latest)
  }
  if (remaining.size) throw new Error('邮箱摘要缺失')
  return page
}

export function useRecentMail(addresses: () => string[], expired: (error:unknown) => boolean) {
  const recent = shallowRef<Page>({})
  const recentFailed = ref(false), retries = ref(0)
  const key = computed(() => addresses().join('\n'))
  const pending = new Map<string, Promise<Page>>()
  const cache = new Map<string, {until: number; preview: Preview}>()
  watch([key, retries], ([value], _, onCleanup) => {
    recentFailed.value = false
    recent.value = {}
    if (!value) {
      pending.clear()
      cache.clear()
      return
    }
    const cached: Page = {}
    const missing = value.split('\n').filter(address => {
      const row = cache.get(address)
      if (!row || row.until < Date.now()) return true
      cached[address] = row.preview
      return false
    })
    recent.value = cached
    if (!missing.length) return
    const batch = missing.join('\n')
    // Changing filters, roles, or pages invalidates the previous result, even during an in-flight request.
    let stale = false
    const timer = setTimeout(async () => {
      let result = pending.get(batch)
      if (!result) {
        result = request(missing)
        pending.set(batch, result)
      }
      try {
        const page = await result
        if (stale) return
        // Reuse recently visited rows while filtering. No metadata survives a refresh or role change.
        if (cache.size + missing.length > 150) cache.clear()
        const until = Date.now() + 15000
        for (const address of missing) cache.set(address, {until, preview:page[address]})
        recent.value = {...cached, ...page}
      } catch (error) {
        if (!stale && !expired(error)) recentFailed.value = true
      } finally {
        if (pending.get(batch) === result) pending.delete(batch)
      }
    }, 240)
    onCleanup(() => { stale = true; clearTimeout(timer) })
  }, {immediate:true})
  return {recent, recentFailed, retryRecent: () => retries.value++}
}
