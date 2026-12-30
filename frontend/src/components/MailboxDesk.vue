<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { api, ApiFailure, idempotencyKey } from '../api'
import { bytes, label } from '../format'
import { relativeTime, useRecentMail } from './mailboxRecent'
import {
  DOMAIN, GIB, MAX_BATCH, TAG_HINT, addressOf, checkPassword, parseBatch, quotaInBytes,
  type Action, type Item, type Mailbox,
} from './mailboxDraft'

const props = defineProps<{ canManage: boolean; refreshKey: number }>()
const emit = defineEmits<{ expired: []; inbox: [address: string, id?: string] }>()
type DialogAction = Action | 'group'
const names: Record<DialogAction, string> = {
  group: '设置分组',
  create: '添加', enable: '启用', disable: '停用', delete: '移入回收站',
  restore: '恢复', password: '重置密码', quota: '调整配额',
}
const explanations: Record<DialogAction, string> = {
  group: '可选择已有分组或输入新名称，最多 32 个字符。留空可移出分组。',
  create: '每行填写一个账号和密码，用制表符、空格或逗号分隔。支持直接粘贴表格中的两列，每次最多 50 个。',
  enable: '启用后，用户可使用原密码登录邮箱。',
  disable: '停用后，用户将无法登录或收发邮件。已有邮件会保留。',
  delete: '移入回收站后，邮箱将停止收发邮件。已有邮件会保留，可在回收站恢复账号。',
  restore: '恢复后邮箱仍为停用状态，请在邮箱列表中启用。',
  password: '保存后原密码将失效。',
  quota: '配额按每个邮箱单独设置，可填写小数。',
}

const rows = shallowRef<Mailbox[]>([])
const loading = ref(true), loadError = ref(''), busy = ref(false)
const search = ref(''), filter = ref<'all' | 'active' | 'disabled'>('all')
const view = ref<'all' | 'stars' | 'trash'>('all'), category = ref(''), group = ref('')
const trash = computed(() => view.value === 'trash')
const groups = computed(() => [...new Set(rows.value.flatMap(row => row.groupName ? [row.groupName] : []))].sort())
const starCount = computed(() => rows.value.filter(row => row.state !== 'deleted' && row.starred).length)
const page = ref(1), pageSize = ref(20), selected = ref<string[]>([])
const directory = ref<HTMLElement>()
const trashCount = computed(() => rows.value.filter(row => row.state === 'deleted').length)
const filtered = computed(() => {
  const term = search.value.trim().toLowerCase()
  return rows.value.filter(row => {
    if (trash.value !== (row.state === 'deleted')) return false
    if (!trash.value && filter.value !== 'all' && row.state !== filter.value) return false
    if (view.value === 'stars' && !row.starred) return false
    if (category.value === '-' ? !!row.groupName : category.value && row.groupName !== category.value.slice(1)) return false
    return row.address.toLowerCase().includes(term)
  })
})
const pages = computed(() => Math.max(1, Math.ceil(filtered.value.length / pageSize.value)))
const start = computed(() => (page.value - 1) * pageSize.value)
const visible = computed(() => filtered.value.slice(start.value, start.value + pageSize.value))
const { recent, recentFailed, retryRecent } = useRecentMail(() => {
  if (!props.canManage || loading.value || loadError.value) return []
  return visible.value.filter(row => row.state === 'active').map(row => row.address)
}, expired)
const listed = computed(() => visible.value.map(row => ({...row, latest: recent.value[row.address]})))
const checked = computed(() => visible.value.filter(row => selected.value.includes(row.address)))
const enabled = computed(() => checked.value.filter(row => row.state === 'active'))
const disabled = computed(() => checked.value.filter(row => row.state === 'disabled'))
const locked = computed(() => busy.value || loading.value || !!loadError.value)
watch([search, filter, view, pageSize, category], () => { page.value = 1 })
watch([page, pageSize, search, filter, view, category, rows], () => {
  selected.value = []
  closeMenus()
})
function clearFilters() {
  search.value = category.value = ''
  filter.value = 'all'
}
function closeMenus() {
  directory.value?.querySelectorAll<HTMLDetailsElement>('details[open]').forEach(el => { el.open = false })
}
function outsideClick(event: Event) {
  if (!(event.target instanceof Element && event.target.closest('.mailbox-actions'))) closeMenus()
}
onMounted(() => document.addEventListener('pointerdown', outsideClick))
onBeforeUnmount(() => document.removeEventListener('pointerdown', outsideClick))
function selectPage() {
  selected.value = checked.value.length === visible.value.length ? [] : visible.value.map(row => row.address)
}
function goTo(n: number) {
  page.value = Math.max(1, Math.min(Math.floor(n) || 1, pages.value))
  directory.value?.scrollIntoView?.({block: 'start'})
}
function jump(event: Event) {
  const field = event.target as HTMLInputElement
  goTo(field.valueAsNumber)
  field.value = String(page.value)
}

const account = ref(''), password = ref(''), defaultQuota = ref<string | number>(1)
const accountField = ref<HTMLInputElement>()
const bulk = ref(''), reveal = ref(false), resetPassword = ref(''), adminPassword = ref('')
const quota = ref<string | number>(1)
const mode = ref<DialogAction | null>(null), targets = shallowRef<Mailbox[]>([])
const dialog = ref<HTMLDialogElement>()
const feedback = ref(''), problem = ref(''), modalError = ref('')
const batchSize = computed(() => bulk.value.split(/\r\n?|\n/).filter(line => line.trim()).length)
const batchHasTag = computed(() => /^\s*[^,，\s]*\+/m.test(bulk.value))
type Change = { action: Action; items: Item[]; key: string }
const awaitingAuth = shallowRef<Change | null>(null)
const modalTitle = computed(() => {
  if (awaitingAuth.value) return '验证管理员身份'
  if (mode.value === 'create') return '批量添加邮箱'
  return mode.value ? names[mode.value] : ''
})

let generation = 0, disposed = false
function clearSecrets() {
  password.value = resetPassword.value = bulk.value = adminPassword.value = ''
  reveal.value = false
}
function closeDialog() {
  clearSecrets()
  awaitingAuth.value = null
  mode.value = null
  modalError.value = ''
  targets.value = []
  if (dialog.value?.open) dialog.value.close()
}
function openDialog(action: DialogAction, list: Mailbox[] = []) {
  if (!props.canManage || locked.value) return
  closeMenus()
  problem.value = feedback.value = ''
  clearSecrets()
  mode.value = action
  targets.value = list
  group.value = list.length === 1 ? list[0].groupName ?? '' : ''
  quota.value = list.length === 1 ? list[0].quotaBytes / GIB : defaultQuota.value
}
watch(modalTitle, title => {
  const el = dialog.value
  if (!title || !el) return
  if (!el.open) el.showModal()
  el.querySelector<HTMLElement>('textarea, input, [data-cancel]')?.focus()
}, {flush: 'post'})
watch(() => props.canManage, allowed => { if (!allowed) closeDialog() })
onBeforeUnmount(() => { disposed = true; closeDialog() })

function expired(error: unknown) {
  if (!(error instanceof ApiFailure && error.status === 401)) return false
  closeDialog()
  rows.value = []
  emit('expired')
  return true
}
function describe(error: unknown) {
  if (error instanceof ApiFailure && error.code === 'PLUS_ADDRESS_UNMAPPED') return TAG_HINT
  return error instanceof Error ? error.message : '请求失败，请稍后重试。'
}
async function load() {
  const request = ++generation
  loading.value = true
  loadError.value = ''
  try {
    const result = await api<{items: Mailbox[]}>('/console/mailboxes')
    if (disposed || request !== generation) return
    if (!Array.isArray(result?.items)) throw new Error('邮箱列表格式异常，请重新加载。')
    // The server returns oldest first. Always show the newest accounts on page one.
    rows.value = result.items.slice().reverse()
    if (category.value.startsWith(':') && !groups.value.includes(category.value.slice(1))) category.value = ''
    page.value = Math.min(page.value, pages.value)
  } catch (error) {
    if (!disposed && request === generation && !expired(error)) {
      loadError.value = '邮箱列表加载失败。' + describe(error)
    }
  } finally {
    if (request === generation) loading.value = false
  }
}
watch(() => props.refreshKey, load, {immediate: true})

function changed(action: Action, count: number, items: Item[]) {
  const who = count === 1 && items.length === 1 ? items[0].address : count + ' 个邮箱'
  feedback.value = who + ' 已' + names[action] + '。'
  if (action === 'restore') feedback.value += '请在邮箱列表中启用。'
  if (action === 'create') {
    account.value = ''
    defaultQuota.value = 1
    view.value = 'all'
    clearFilters()
    page.value = 1
    nextTick(() => accountField.value?.focus())
  }
}

function checkAvailability(items: Item[]) {
  const existing = new Map(rows.value.map(row => [row.address, row.state]))
  for (const item of items) {
    const state = existing.get(item.address)
    if (state === 'deleted') throw new Error(item.address + ' 在回收站中，请先恢复账号。')
    if (state) throw new Error(item.address + ' 已存在。')
  }
}

// Retain the exact request only while a second authentication step is required.
async function change(request: Change) {
  const {action, items, key} = request
  busy.value = true
  clearSecrets()
  problem.value = feedback.value = modalError.value = ''
  try {
    const result = await api<{count: number; action: Action}>('/console/mailboxes/change', 'POST', {action, items}, key)
    if (disposed) return
    closeDialog()
    if (result?.action === action && result.count === items.length) changed(action, result.count, items)
    else problem.value = '服务端未确认全部操作，请核对邮箱列表和任务记录，避免重复提交。'
    selected.value = []
    void load()
  } catch (error) {
    if (disposed || expired(error) || !props.canManage) return
    if (error instanceof ApiFailure && error.code === 'REAUTH_REQUIRED') {
      awaitingAuth.value = request
    } else if (error instanceof ApiFailure && ['NETWORK_UNAVAILABLE', 'INVALID_SERVER_RESPONSE',
      'OPERATION_UNCONFIRMED', 'OPERATION_IN_PROGRESS'].includes(error.code)) {
      closeDialog()
      problem.value = '操作结果尚未确认。请核对邮箱列表和任务记录，避免重复提交。'
      void load()
    } else {
      awaitingAuth.value = null
      if (mode.value) modalError.value = describe(error)
      else { closeDialog(); problem.value = describe(error) }
    }
  } finally {
    busy.value = false
  }
}

function add() {
  if (!props.canManage || locked.value) return
  feedback.value = problem.value = ''
  try {
    const item = {address: addressOf(account.value), password: checkPassword(password.value), quotaBytes: quotaInBytes(defaultQuota.value)}
    checkAvailability([item])
    void change({action: 'create', items: [item], key: idempotencyKey()})
  } catch (error) { problem.value = describe(error) }
}

async function organize(action: 'star' | 'unstar' | 'group', list: Mailbox[]) {
  if (!props.canManage || locked.value || !list.length) return
  const addresses = list.map(row => row.address)
  const name = group.value.trim()
  if (action === 'group' && ([...name].length > 32 || /[\p{Cc}\p{Cf}]/u.test(name))) {
    modalError.value = '分组名称最多 32 个字符，不能包含控制字符。'
    return
  }
  problem.value = feedback.value = modalError.value = ''
  busy.value = true
  try {
    const body = action === 'group' ? {action, addresses, group: name} : {action, addresses}
    const result = await api<{count: number}>('/console/mailboxes/organize', 'POST', body)
    if (disposed || !props.canManage) return
    if (result?.count !== addresses.length) throw new Error('未确认全部变更，请刷新列表核对。')
    const changed = new Set(addresses)
    const fields = action === 'group' ? {groupName: name || null} : {starred: action === 'star'}
    rows.value = rows.value.map(row => changed.has(row.address) ? {...row, ...fields} : row)
    if (category.value.startsWith(':') && !groups.value.includes(category.value.slice(1))) category.value = ''
    page.value = Math.min(page.value, pages.value)
    if (action === 'group') closeDialog()
  } catch (error) {
    if (disposed || expired(error)) return
    if (mode.value === 'group') modalError.value = describe(error)
    else problem.value = describe(error)
  } finally { busy.value = false }
}

async function confirm() {
  if (!props.canManage || busy.value) return
  modalError.value = ''
  if (awaitingAuth.value) {
    busy.value = true
    try {
      await api('/auth/reauth', 'POST', {password: adminPassword.value})
      if (!disposed && props.canManage && awaitingAuth.value) await change(awaitingAuth.value)
    } catch (error) {
      if (!disposed && !expired(error)) modalError.value = describe(error)
    } finally {
      adminPassword.value = ''
      busy.value = false
    }
    return
  }
  const action = mode.value
  if (!action) return
  if (action === 'group') return organize('group', targets.value)
  try {
    const items = action === 'create' ? parseBatch(bulk.value, quotaInBytes(quota.value))
      : targets.value.map(({address}) => {
        if (action === 'password') return {address, password: checkPassword(resetPassword.value)}
        if (action === 'quota') return {address, quotaBytes: quotaInBytes(quota.value)}
        return {address}
      })
    if (action === 'create') checkAvailability(items)
    await change({action, items, key: idempotencyKey()})
  } catch (error) { modalError.value = describe(error) }
}
</script>

<template>
  <div class="mailbox-desk">
    <section v-if="canManage" class="panel new-mailbox" aria-labelledby="add-title">
      <header>
        <h2 id="add-title">添加邮箱</h2>
        <button class="quiet bulk-trigger" :disabled="locked" @click="openDialog('create')">
          <svg viewBox="0 0 24 24" aria-hidden="true"><rect x="8" y="8" width="13" height="13" rx="2"/><path d="M5 16H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v1M11 12h7m-7 4h7"/></svg>
          批量添加
        </button>
      </header>
      <form autocomplete="off" class="quick-add" @submit.prevent="add">
        <label>邮箱账号
          <span class="with-unit">
            <input ref="accountField" v-model="account" required placeholder="账号或完整邮箱" aria-label="邮箱账号"
              inputmode="email" autocapitalize="none" spellcheck="false" :disabled="busy">
            <span v-if="!account.includes('@')">{{ DOMAIN }}</span>
          </span>
        </label>
        <label>邮箱密码
          <input v-model="password" type="password" aria-label="邮箱密码" autocomplete="new-password"
            placeholder="至少 8 个字符，最多 72 字节" required :disabled="busy">
        </label>
        <label>配额
          <span class="with-unit">
            <input v-model="defaultQuota" type="number" aria-label="配额（GiB）" step="any" required :disabled="busy">
            <span>GiB</span>
          </span>
        </label>
        <button class="add-btn" :disabled="locked" type="submit">
          <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12h14M12 5v14"/></svg>
          添加
        </button>
      </form>
      <p v-if="account.includes('+')" class="tag-info">{{ TAG_HINT }}</p>
    </section>
    <div v-if="feedback || problem" :class="['notice', problem ? 'danger' : 'success']" :role="problem ? 'alert' : 'status'">
      <button class="quiet" aria-label="关闭提示" @click="feedback = problem = ''">关闭</button>
      {{ problem || feedback }}
    </div>

    <section ref="directory" class="panel directory" aria-label="邮箱目录" :aria-busy="loading">
      <header class="list-controls">
        <div class="views">
          <button :aria-pressed="view === 'all'" @click="view = 'all'">邮箱列表
            <span v-if="(!loading && !loadError) || rows.length">{{ (rows.length - trashCount).toLocaleString('zh-CN') }}</span>
          </button>
          <button :aria-pressed="view === 'stars'" @click="view = 'stars'">收藏
            <span v-if="(!loading && !loadError) || rows.length">{{ starCount.toLocaleString('zh-CN') }}</span>
          </button>
          <button :aria-pressed="trash" @click="view = 'trash'">回收站
            <span v-if="(!loading && !loadError) || rows.length">{{ trashCount.toLocaleString('zh-CN') }}</span>
          </button>
        </div>
        <div class="search-controls">
          <div class="search">
            <svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="10" cy="10" r="7"/><path d="m15 15 6 6"/></svg>
            <input v-model="search" type="search" aria-label="搜索邮箱" placeholder="搜索账号或邮箱地址" spellcheck="false">
          </div>
          <select v-model="category" aria-label="筛选分组">
            <option value="">全部分组</option>
            <option value="-">未分组</option>
            <option v-for="name in groups" :key="name" :value="':' + name">{{ name }}</option>
          </select>
          <select v-if="!trash" v-model="filter" aria-label="筛选状态">
            <option value="all">全部状态</option>
            <option value="active">已启用</option>
            <option value="disabled">已停用</option>
          </select>
        </div>
      </header>
      <div v-if="loadError" class="notice danger" role="alert">
        <button class="quiet" @click="load">重新加载</button>
        {{ loadError }}{{ rows.length ? '以下为上次加载的结果。' : '' }}
      </div>
      <div v-if="canManage && recentFailed" class="notice warning" role="alert">
        <button class="quiet" @click="retryRecent">重试</button>
        最近邮件暂时无法加载，仍可点击邮箱地址查看收件箱。
      </div>
      <div v-if="canManage && checked.length" class="selection">
        <strong>本页已选 {{ checked.length }} 个</strong>
        <button v-if="trash" class="quiet" :disabled="locked" @click="openDialog('restore', checked)">批量恢复</button>
        <template v-else>
          <button v-if="checked.some(row => !row.starred)" class="quiet" :disabled="locked" @click="organize('star', checked)">收藏</button>
          <button v-if="checked.some(row => row.starred)" class="quiet" :disabled="locked" @click="organize('unstar', checked)">取消收藏</button>
          <button class="quiet" :disabled="locked" @click="openDialog('group', checked)">设置分组</button>
          <button v-if="disabled.length" class="quiet" :disabled="locked" @click="openDialog('enable', disabled)">启用 {{ disabled.length }} 个</button>
          <button v-if="enabled.length" class="quiet" :disabled="locked" @click="openDialog('disable', enabled)">停用 {{ enabled.length }} 个</button>
          <button class="quiet" :disabled="locked" @click="openDialog('quota', checked)">调整配额</button>
          <button class="quiet remove" :disabled="locked" @click="openDialog('delete', checked)">批量删除</button>
        </template>
        <button class="quiet clear" @click="selected = []">取消选择</button>
      </div>
      <table v-if="visible.length" :class="{readonly: !canManage, live: canManage && !trash}" :aria-label="trash ? '回收站' : '邮箱列表'">
        <thead><tr>
          <th v-if="canManage" class="check">
            <input type="checkbox" :disabled="locked" aria-label="全选本页"
              :checked="checked.length === visible.length" :indeterminate="checked.length > 0 && checked.length < visible.length"
              @change="selectPage">
          </th>
          <th class="address">邮箱地址</th>
          <th v-if="canManage && !trash" class="mail-title">最近邮件</th>
          <th class="state-title">状态</th><th class="quota-title">配额</th>
          <th v-if="canManage" class="actions">操作</th>
        </tr></thead>
        <tbody>
          <tr v-for="row in listed" :key="row.address" :class="{chosen: selected.includes(row.address)}">
            <td v-if="canManage" class="check">
              <input v-model="selected" type="checkbox" :disabled="locked" :value="row.address" :aria-label="'选择 ' + row.address">
            </td>
            <td class="address">
              <div class="identity">
                <button v-if="canManage && !trash" class="quiet star" :aria-pressed="!!row.starred" :disabled="locked"
                  :aria-label="(row.starred ? '取消收藏 ' : '收藏 ') + row.address"
                  @click="organize(row.starred ? 'unstar' : 'star', [row])">
                  <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 2l3.1 6.5 7.1 1-5.1 5 1.2 7-6.3-3.3-6.3 3.3 1.2-7-5.1-5 7.1-1Z"/></svg>
                </button>
                <div class="identity-text">
                  <button v-if="canManage && row.state === 'active'" class="quiet address-link" :title="'打开收件箱 ' + row.address"
                    @click="emit('inbox', row.address)">{{ row.address }}</button>
                  <span v-else>{{ row.address }}</span>
                  <button v-if="canManage && !trash" class="quiet group" :disabled="locked" :title="'设置分组 ' + row.address"
                    @click="openDialog('group', [row])">
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 5h7l2 3h9v11H3Z"/></svg>
                    <span>{{ row.groupName || '未分组' }}</span>
                  </button>
                  <small v-else-if="row.groupName">{{ row.groupName }}</small>
                </div>
              </div>
            </td>
            <td v-if="canManage && !trash" class="latest">
              <span v-if="row.state !== 'active'">—</span>
              <span v-else-if="row.latest === 'hidden'">内容已保护</span>
              <button v-else-if="row.latest" class="quiet mail-preview" :class="{unread: row.latest.unread}"
                @click="emit('inbox', row.address, row.latest.id)">
                <span dir="auto">{{ row.latest.subject || '无主题' }}</span>
                <small><span dir="auto">{{ row.latest.sender || '未知发件人' }}</span>
                  <time :title="new Date(row.latest.receivedAt).toLocaleString('zh-CN')">{{ relativeTime(row.latest.receivedAt) }}</time>
                </small>
              </button>
              <span v-else>{{ row.latest === null ? '暂无邮件' : recentFailed || loadError ? '加载失败' : '读取中…' }}</span>
            </td>
            <td><span class="state" :class="row.state">{{ row.state === 'deleted' ? '已删除' : label(row.state) }}</span></td>
            <td class="size" :title="row.quotaBytes + ' 字节'">{{ bytes(row.quotaBytes).replace('.0 ', ' ') }}</td>
            <td v-if="canManage" class="actions">
              <button v-if="trash" class="quiet" :disabled="locked" @click="openDialog('restore', [row])">恢复</button>
              <template v-else>
                <button v-if="row.state === 'active'" class="quiet" @click="emit('inbox', row.address)">收件箱</button>
                <button v-else class="quiet" :disabled="locked" @click="openDialog('enable', [row])">启用</button>
                <details class="mailbox-actions" name="mailbox-actions" @keydown.esc="closeMenus">
                  <summary :aria-label="'更多操作 ' + row.address">更多
                    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>
                  </summary>
                  <div>
                    <button class="quiet" :disabled="locked" @click="openDialog('password', [row])">重置密码</button>
                    <button class="quiet" :disabled="locked" @click="openDialog('quota', [row])">调整配额</button>
                    <button v-if="row.state === 'active'" class="quiet" :disabled="locked" @click="openDialog('disable', [row])">停用</button>
                    <button class="quiet remove" :disabled="locked" @click="openDialog('delete', [row])">删除</button>
                  </div>
                </details>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
      <div v-else-if="!loadError" class="empty" role="status">
        <template v-if="loading">正在加载邮箱…</template>
        <template v-else-if="search || category || (!trash && filter !== 'all')">
          没有符合条件的邮箱
          <button class="quiet" @click="clearFilters">清除筛选</button>
        </template>
        <template v-else-if="view === 'stars'">暂无收藏的邮箱</template>
        <template v-else>{{ trash ? '回收站为空' : '暂无邮箱' }}</template>
      </div>
      <footer v-if="visible.length" class="pagination">
        <span>{{ start + 1 }}–{{ start + visible.length }} / 共 {{ filtered.length }} 个</span>
        <select v-model="pageSize" aria-label="每页显示数量">
          <option v-for="number in [10, 20, MAX_BATCH]" :key="number" :value="number">{{ number }} 个 / 页</option>
        </select>
        <div>
          <button class="secondary" :disabled="page === 1" @click="goTo(page - 1)">上一页</button>
          <input type="number" aria-label="跳至页码" :value="page" min="1" :max="pages"
            @change="jump">
          <span>/ {{ pages }}</span>
          <button class="secondary" :disabled="page === pages" @click="goTo(page + 1)">下一页</button>
        </div>
      </footer>
    </section>

    <dialog ref="dialog" class="modal mailbox-dialog" aria-labelledby="mailbox-dialog-title" @cancel.prevent="!busy && closeDialog()">
      <form v-if="modalTitle" autocomplete="off" @submit.prevent="confirm">
        <h2 id="mailbox-dialog-title">{{ modalTitle }}</h2>
        <template v-if="awaitingAuth">
          <p>输入管理员密码，验证后将继续执行「{{ names[awaitingAuth.action] }}」操作，涉及 {{ awaitingAuth.items.length }} 个邮箱。</p>
          <label>管理员密码<input v-model="adminPassword" type="password" required autocomplete="current-password" :disabled="busy"></label>
        </template>
        <template v-else-if="mode">
          <p>{{ explanations[mode] }}</p>
          <template v-if="mode === 'create'">
            <label>账号和密码
              <textarea v-model="bulk" :class="{concealed: !reveal}" rows="6" required placeholder="粘贴账号和密码，每行一组"
                spellcheck="false" autocomplete="off" autocapitalize="none" :disabled="busy"/>
            </label>
            <div class="batch-count">
              <label class="checkbox-label"><input v-model="reveal" type="checkbox" :disabled="busy">显示粘贴内容</label>
              <span>{{ batchSize }} / {{ MAX_BATCH }}</span>
            </div>
            <p v-if="batchSize > MAX_BATCH" class="tag-info" role="alert">每次最多添加 {{ MAX_BATCH }} 个邮箱，请分批提交。</p>
            <p v-if="batchHasTag" class="tag-info">{{ TAG_HINT }}</p>
          </template>
          <template v-else>
            <strong v-if="targets.length > 1">将操作以下 {{ targets.length }} 个邮箱</strong>
            <ul><li v-for="target in targets" :key="target.address">{{ target.address }}</li></ul>
          </template>
          <label v-if="mode === 'group'">分组名称
            <input v-model="group" list="mailbox-groups" placeholder="选择已有分组或输入新名称" :disabled="busy">
            <datalist id="mailbox-groups"><option v-for="name in groups" :key="name" :value="name"/></datalist>
          </label>
          <label v-if="mode === 'password'">新邮箱密码
            <input v-model="resetPassword" type="password" autocomplete="new-password" placeholder="至少 8 个字符，最多 72 字节" required :disabled="busy">
          </label>
          <label v-if="mode === 'create' || mode === 'quota'">每个邮箱的配额（GiB）
            <input v-model="quota" type="number" step="any" required :disabled="busy">
          </label>
        </template>
        <p v-if="modalError" role="alert" class="notice danger">{{ modalError }}</p>
        <footer class="dialog-footer">
          <button data-cancel type="button" class="secondary" :disabled="busy" @click="closeDialog">取消</button>
          <button type="submit" :class="{destructive: !awaitingAuth && (mode === 'delete' || mode === 'disable')}"
            :disabled="busy || (!awaitingAuth && mode === 'create' && batchSize > MAX_BATCH)">
            {{ busy ? '正在提交…' : awaitingAuth ? '验证并继续' : mode ? '确认' + names[mode] : '确定' }}
          </button>
        </footer>
      </form>
    </dialog>
  </div>
</template>

<style scoped src="./MailboxDesk.css"></style>
