import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {enableAutoUnmount, flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import {api, ApiFailure, idempotencyKey} from '../src/api'
import MailboxDesk from '../src/components/MailboxDesk.vue'
import {GIB, addressOf, checkPassword, parseBatch, quotaInBytes} from '../src/components/mailboxDraft'

vi.mock('../src/api', async importOriginal => ({
  ...await importOriginal<typeof import('../src/api')>(),
  api: vi.fn(),
  idempotencyKey: vi.fn(() => 'synthetic-mailbox-key-01'),
}))

const get = '/console/mailboxes'
const post = get + '/change'
const organize = get + '/organize'
const recent = '/console/recent'
const call = vi.mocked(api)
const rows = Array.from({length:2608}, (_, index) => ({
  address:'fixture' + index + '@astrogate.sbs',
  state:index === 2607 ? 'deleted' : index % 2 ? 'disabled' : 'active',
  quotaBytes:GIB,
  groupName:index < 4 ? '客户' : null,
  starred:index === 1,
}))
const props = {canManage:true, refreshKey:0}
const testPassword = 'dummy-01'
enableAutoUnmount(afterEach)
beforeEach(() => {
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  HTMLDialogElement.prototype.showModal = function() {this.open = true}
  HTMLDialogElement.prototype.close = function() {this.open = false}
  call.mockReset().mockImplementation(async (path, method, body:any) => {
    if (path === get && !method) return {items:rows.slice().reverse()}
    if (path === organize && method === 'POST') return {count:body.addresses.length}
    if (path === recent && method === 'POST') return {items:body.addresses.map((address:string)=>({address,latest:null}))}
    if (path === post && method === 'POST') return {action:body.action, count:body.items.length}
    throw new Error('Unexpected request')
  })
  vi.mocked(idempotencyKey).mockClear()
})
afterEach(() => vi.useRealTimers())
async function desk(canManage = true) {
  const wrapper = mount(MailboxDesk, {props:{...props,canManage}})
  await flushPromises()
  return wrapper
}
async function button(w:VueWrapper, name:string, inSelector='') {
  await w.findAll(inSelector + ' button').find(b => b.text().includes(name))!.trigger('click')
}
async function submit(w:VueWrapper, selector='dialog form') {
  await w.get(selector).trigger('submit')
  await flushPromises()
}

describe('MailboxDesk input', () => {
  it('normalizes full addresses and rejects invalid local parts and other domains', () => {
    expect(addressOf('  S.T_1@Astrogate.sbs ')).toBe('s.t_1@astrogate.sbs')
    for (const invalid of ['.user','s..t','t.','a@e.test','x@@astrogate.sbs','x'.repeat(65)]) {
      expect(() => addressOf(invalid)).toThrow()
    }
    expect(quotaInBytes(1024)).toBe(1024*GIB)
    expect(quotaInBytes(1/1024)).toBe(1024**2)
    expect(() => quotaInBytes(0)).toThrow()
    expect(() => quotaInBytes(1025)).toThrow()
  })
  it('enforces bounds in characters and UTF-8 bytes without trimming passwords', () => {
    expect(checkPassword(' a  b   ')).toBe(' a  b   ')
    expect(checkPassword('密'.repeat(24))).toHaveLength(24)
    for (const bad of ['a'.repeat(7), ' '.repeat(8), 'a'.repeat(73), '密'.repeat(25), '1234567\t']) {
      expect(() => checkPassword(bad)).toThrow()
    }
  })
  it('checks duplicates, actual line numbers and the 50-row cap without reflecting sensitive input', () => {
    expect(() => parseBatch('a dummy-01\n\nA@astrogate.sbs\tdummy-02', GIB)).toThrow(/第 3 行.*重复/)
    expect(() => parseBatch('single-secret-column',GIB)).toThrow(/^((?!single-secret-column).)*$/)
    const line = (i:number) => 'u' + i + '\t' + testPassword
    const lines = Array.from({length:50},(_,i)=>line(i)).join('\r\n')
    expect(parseBatch(lines,GIB)).toHaveLength(50)
    expect(() => parseBatch(lines+'\n'+line(50), GIB)).toThrow(/50/)
  })
})

describe('MailboxDesk', () => {
  it('searches the full inventory, paginates on the client and resets selection on filters', async () => {
    const w = await desk()
    expect(w.findAll('tbody tr')).toHaveLength(20)
    await w.get('thead input').setValue(true)
    expect(w.get('.selection').text()).toContain('20 个')
    await button(w,'下一页')
    expect(w.find('.selection').exists()).toBe(false)
    expect(w.get('tbody tr').text()).toContain('fixture20@')
    await w.get('[aria-label="搜索邮箱"]').setValue('FIXTURE2606')
    expect(w.get('tbody tr').text()).toContain('fixture2606@')
    await w.get('[aria-label="筛选状态"]').setValue('disabled')
    expect(w.findAll('tbody tr')).toHaveLength(0)
    expect(call).toHaveBeenCalledTimes(1)
  })
  it('creates with the default quota and clears the password, including on mapped-tag errors', async () => {
    const w = await desk()
    const account = w.get('[aria-label="邮箱账号"]')
    const password = w.get('[aria-label="邮箱密码"]')
    await account.setValue(' Example ')
    await password.setValue(testPassword)
    await submit(w, '.quick-add')
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'create',items:[
      {address:'example@astrogate.sbs',password:testPassword,quotaBytes:GIB},
    ]}, 'synthetic-mailbox-key-01')
    expect((password.element as HTMLInputElement).value).toBe('')
    await account.setValue('e+tag@astrogate.sbs')
    expect(w.text()).toContain('映射')
    await password.setValue(testPassword)
    call.mockRejectedValueOnce(new ApiFailure('PLUS_ADDRESS_UNMAPPED','unmapped',409))
    await submit(w, '.quick-add')
    expect(w.get('[role="alert"]').text()).toContain('未映射')
    expect((password.element as HTMLInputElement).value).toBe('')
  })
  it('submits only the intended batch, preserving password punctuation', async () => {
    const w = await desk()
    await button(w, '批量添加')
    await w.get('textarea').setValue('Test1\ta, b .21\nTest2@astrogate.sbs,dummy-02')
    await w.get('dialog input[type="number"]').setValue('0.5')
    await submit(w)
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'create',items:[
      {address:'test1@astrogate.sbs',password:'a, b .21',quotaBytes:GIB/2},
      {address:'test2@astrogate.sbs',password:'dummy-02',quotaBytes:GIB/2},
    ]}, expect.any(String))
    expect(w.find('textarea').exists()).toBe(false)
  })
  it('confirms mixed selections, only submits applicable targets and omits unrelated fields', async () => {
    const w = await desk()
    await w.get('thead input').setValue(true)
    await button(w,'停用 10 个','.selection')
    expect(call).toHaveBeenCalledTimes(1)
    await submit(w)
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'disable',items:rows.slice(0,20)
      .filter(row=>row.state==='active').map(({address})=>({address}))},expect.any(String))
    await button(w,'配额','tbody')
    await w.get('dialog input[type="number"]').setValue('2')
    await submit(w)
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'quota',items:[
      {address:rows[0].address,quotaBytes:2*GIB},
    ]}, expect.any(String))
  })
  it('requires confirmation, supports cancel, delete and restore, and explains the disabled state', async () => {
    const w = await desk()
    await button(w,'删除','tbody')
    await button(w,'取消','dialog')
    expect(call).toHaveBeenCalledTimes(1)
    await button(w,'删除','tbody')
    await submit(w)
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'delete',items:[{address:rows[0].address}]},expect.any(String))
    await button(w,'回收站','.views')
    expect(w.findAll('tbody tr')).toHaveLength(1)
    await button(w,'恢复','tbody')
    expect(w.get('dialog').text()).toContain('停用')
    await submit(w)
    expect(call).toHaveBeenCalledWith(post,'POST',{action:'restore',items:[{address:rows[2607].address}]},expect.any(String))
  })
  it('keeps a single idempotency key through failed and successful admin verification', async () => {
    const w = await desk()
    await button(w,'重置密码','tbody')
    await w.get('dialog input').setValue(testPassword)
    call.mockRejectedValueOnce(new ApiFailure('REAUTH_REQUIRED','verify',403))
    await submit(w)
    expect(w.find('dialog input[autocomplete="new-password"]').exists()).toBe(false)
    call.mockRejectedValueOnce(new ApiFailure('REAUTH_FAILED','管理员密码错误',403))
    await w.get('dialog input').setValue('wrong')
    await submit(w)
    expect(w.get('dialog').text()).toContain('密码错误')
    expect((w.get('dialog input').element as HTMLInputElement).value).toBe('')
    call.mockResolvedValueOnce({})
    await w.get('dialog input').setValue('admin-fixture')
    await submit(w)
    expect(call).toHaveBeenCalledWith('/auth/reauth','POST',{password:'admin-fixture'})
    expect(idempotencyKey).toHaveBeenCalledTimes(1)
    const writes = call.mock.calls.filter(([path]) => path === post)
    expect(writes).toHaveLength(2)
    expect(writes[0]).toEqual([post,'POST',{action:'password',items:[
      {address:rows[0].address,password:testPassword},
    ]},'synthetic-mailbox-key-01'])
    expect(writes[1]).toEqual(writes[0])
    expect(w.find('dialog form').exists()).toBe(false)
  })
  it('offers read-only access, reloads on refresh and emits expiry on HTTP 401', async () => {
    const w = await desk(false)
    expect(w.find('.quick-add, tbody button, input[type=checkbox]').exists()).toBe(false)
    call.mockRejectedValueOnce(new ApiFailure('AUTH_REQUIRED','expired',401))
    await w.setProps({refreshKey:1})
    await flushPromises()
    expect(w.emitted('expired')).toHaveLength(1)
    expect(w.find('tbody').exists()).toBe(false)
  })
  it('identifies accounts already in the recycle bin before sending any credentials', async () => {
    const w = await desk()
    await w.get('[aria-label="邮箱账号"]').setValue('FIXTURE2607')
    await w.get('[aria-label="邮箱密码"]').setValue(testPassword)
    await submit(w, '.quick-add')
    expect(w.get('[role="alert"]').text()).toContain('回收站')
    expect(call).toHaveBeenCalledTimes(1)
  })
  it('refreshes after an unconfirmed write without replaying or leaving an active confirmation', async () => {
    const w = await desk()
    await button(w,'删除','tbody')
    call.mockRejectedValueOnce(new ApiFailure('NETWORK_UNAVAILABLE','offline',0))
    await submit(w)
    expect(w.find('dialog form').exists()).toBe(false)
    expect(w.get('[role="alert"]').text()).toContain('避免重复提交')
    expect(call.mock.calls.map(([path]) => path)).toEqual([get,post,get])
  })
  it('shows new mailboxes first and resets group and star filters after creating', async () => {
    const w = await desk()
    await button(w,'收藏','.views')
    await w.get('[aria-label="筛选分组"]').setValue(':客户')
    await w.get('[aria-label="邮箱账号"]').setValue('newest')
    await w.get('[aria-label="邮箱密码"]').setValue(testPassword)
    const created = {...rows[0], address:'newest@astrogate.sbs',groupName:null}
    call.mockResolvedValueOnce({action:'create',count:1})
    call.mockResolvedValueOnce({items:[...rows.slice().reverse(),created]})
    await submit(w,'.quick-add')
    expect(w.get('tbody tr').text()).toContain(created.address)
    expect(w.findAll('tbody tr')).toHaveLength(20)
  })
  it('stars and unstars rows without resending mailbox changes, filters by group and stars', async () => {
    const w = await desk()
    await w.get('tbody .star').trigger('click')
    await flushPromises()
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'star',addresses:[rows[0].address]})
    await button(w,'收藏','.views')
    expect(w.findAll('tbody tr')).toHaveLength(2)
    await w.get('[aria-label="筛选分组"]').setValue('-')
    expect(w.findAll('tbody tr')).toHaveLength(0)
    await w.get('[aria-label="筛选分组"]').setValue(':客户')
    await w.get('thead input').setValue(true)
    await button(w,'取消收藏','.selection')
    await flushPromises()
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'unstar',addresses:rows.slice(0,2).map(r=>r.address)})
    expect(w.findAll('tbody tr')).toHaveLength(0)
  })
  it('sets and removes a group on the server and validates names', async () => {
    const w = await desk()
    await w.get('thead input').setValue(true)
    await button(w,'设置分组','.selection')
    await w.get('dialog input').setValue('a'.repeat(33))
    await submit(w)
    expect(w.get('dialog').text()).toContain('最多 32')
    expect(call).toHaveBeenCalledTimes(1)
    await w.get('dialog input').setValue(' 运营 ')
    await submit(w)
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'group',addresses:rows.slice(0,20).map(r=>r.address),group:'运营'})
    await w.get('[aria-label="筛选分组"]').setValue(':运营')
    expect(w.findAll('tbody tr')).toHaveLength(20)
    await w.get('tbody .group').trigger('click')
    await w.get('dialog input').setValue('')
    await submit(w)
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'group',addresses:[rows[0].address],group:''})
    expect(w.findAll('tbody tr')).toHaveLength(19)
  })
  it('reads only active visible rows and never renders protected metadata or emits its id', async () => {
    const w = await desk()
    const addresses = rows.slice(0,20).filter(row=>row.state==='active').map(row=>row.address)
    const mail = {subject:'项目周报', sender:'收发组', receivedAt:Date.now()-120000, unread:true, protected:false,id:'b'.repeat(64)}
    const hidden = {...mail,protected:true,subject:'不应显示的主题',sender:'不应显示的发件人',id:'c'.repeat(64)}
    const suspicious = {...mail,subject:'登录验证码'}
    call.mockResolvedValueOnce({items:addresses.map((address,i)=>({address, latest:[mail,hidden,suspicious][i] ?? null}))})
    await vi.advanceTimersByTimeAsync(300)
    expect(call).toHaveBeenCalledWith(recent,'POST',{addresses})
    expect(w.get('.mail-preview').text()).toContain('项目周报')
    expect(w.get('.mail-preview').text()).toContain('2 分钟前')
    expect(w.html()).not.toContain('不应显示')
    expect(w.html()).not.toContain(hidden.id)
    expect(w.html()).not.toContain('登录验证码')
    expect(w.findAll('.mail-preview')).toHaveLength(1)
    expect(w.text().match(/内容已保护/g)).toHaveLength(2)
    await w.get('.mail-preview').trigger('click')
    await w.get('.address-link').trigger('click')
    expect(w.emitted('inbox')).toEqual([[rows[0].address,mail.id],[rows[0].address]])
  })
  it('debounces searches, deduplicates stable pages, validates recent coverage and supports retry', async () => {
    const w = await desk()
    const search = w.get('[aria-label="搜索邮箱"]')
    await search.setValue('fixture2')
    await vi.advanceTimersByTimeAsync(120)
    await search.setValue('fixture2606')
    call.mockResolvedValueOnce({items:[]})
    await vi.advanceTimersByTimeAsync(300)
    expect(w.get('[role="alert"]').text()).toContain('重试')
    expect(call).toHaveBeenCalledTimes(2)
    expect(call).toHaveBeenCalledWith(recent,'POST',{addresses:[rows[2606].address]})
    await button(w,'重试')
    await vi.advanceTimersByTimeAsync(300)
    expect(w.text()).toContain('暂无邮件')
    await search.setValue('fixture2606@')
    await vi.advanceTimersByTimeAsync(300)
    expect(call).toHaveBeenCalledTimes(3)
  })
  it('never requests summaries or shows inbox buttons without management permission', async () => {
    const w = await desk(false)
    await vi.advanceTimersByTimeAsync(300)
    expect(call).toHaveBeenCalledTimes(1)
    expect(w.find('.latest, .address-link, .mailbox-actions, .star').exists()).toBe(false)
  })
  it('drops a stale response and reuses matching active rows until manual refresh', async () => {
    const w = await desk()
    let finish!: (value:unknown) => void
    call.mockImplementationOnce(() => new Promise(resolve => {finish = resolve}))
    await vi.advanceTimersByTimeAsync(300)
    await button(w,'下一页')
    await vi.advanceTimersByTimeAsync(300)
    const old = rows.slice(0,20).filter(r=>r.state==='active')
    finish({items:old.map(({address})=>({address,latest:null}))})
    await flushPromises()
    expect(w.get('tbody tr .latest').text()).toBe('暂无邮件')
    const search = w.get('[aria-label="搜索邮箱"]')
    await search.setValue('fixture20@')
    await vi.advanceTimersByTimeAsync(300)
    expect(call).toHaveBeenCalledTimes(3)
    await w.setProps({refreshKey:1})
    await vi.advanceTimersByTimeAsync(300)
    expect(call).toHaveBeenCalledTimes(5)
    expect(call).toHaveBeenLastCalledWith(recent,'POST',{addresses:[rows[20].address]})
  })
})
