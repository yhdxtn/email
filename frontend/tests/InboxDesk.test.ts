import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {enableAutoUnmount, flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import {api, ApiFailure} from '../src/api'
import InboxDesk from '../src/components/InboxDesk.vue'

vi.mock('../src/api', async importOriginal => ({
  ...await importOriginal<typeof import('../src/api')>(),
  api: vi.fn(),
}))

const directory = '/console/mailboxes'
const activity = '/console/activity'
const recent = '/console/recent'
const request = vi.mocked(api)
const address = (i:number) => 'box-' + i + '@example.test'
const accounts = Array.from({length:38}, (_, i) => ({
  address:address(i), starred:i%2===0, groupName:i%3===0?'研发':'运营',
  state:i===37?'deleted':i===36?'disabled':'active',
}))
// 35 mailboxes with messages, one empty, two inactive. Activity order intentionally
// differs from directory order, and the summaries arrive in yet another order.
const ranked = Array.from({length:35}, (_, i) => address(i*9%35))
const messageId = (rank:number) => (rank+1).toString(16).padStart(64,'0')
function summary(recipient:string) {
  const rank = ranked.indexOf(recipient)
  if (rank < 0) return null
  return {
    id: messageId(rank), protected:rank===1, unread:rank===0,
    sender: rank===1?'隐藏发件人':'业务部',
    subject: rank===1?'保密主题':rank===2?'登录验证码':'会议纪要',
    receivedAt: Date.UTC(2026,11,1) - rank*60000,
  }
}

enableAutoUnmount(afterEach)
beforeEach(() => {
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  request.mockReset()
})
afterEach(() => { vi.useRealTimers() })

async function settle() {
  await flushPromises()
  await vi.advanceTimersByTimeAsync(300)
  await flushPromises()
}
async function setup(failPath?:string, status=503) {
  request.mockImplementation(async (path, method, body) => {
    if (path===failPath) throw new ApiFailure('TEST_FAILURE','模拟请求失败',status)
    if (path===directory) return {items:accounts}
    if (path===activity) return {addresses:[address(37),address(36),...ranked]}
    if (path===recent && method==='POST') {
      const {addresses} = body as {addresses:string[]}
      return {items:addresses.slice().reverse().map(address=>({address,latest:summary(address)}))}
    }
    throw new Error('Unexpected request')
  })
  const w = mount(InboxDesk,{props:{refreshKey:0}})
  await settle()
  return w
}
const recipients = (w:VueWrapper) => w.findAll('.recipient').map(row=>row.text())
const reads = () => request.mock.calls.filter(([path])=>path===recent)
async function click(w:VueWrapper, text:string) {
  await w.findAll('button').find(button=>button.text()===text)!.trigger('click')
  await settle()
}

describe('InboxDesk', () => {
  it('uses global activity order before paginating and requests only that page of active mailboxes',async()=>{
    const w = await setup()
    expect(request).toHaveBeenCalledWith(activity)
    expect(w.get('.scope').text()).toContain('从新到旧')
    expect(reads()).toEqual([[recent,'POST',{addresses:ranked.slice(0,30)}]])
    expect(recipients(w)).toEqual(ranked.slice(0,30))
    await click(w,'下一页')
    expect(recipients(w)).toEqual(ranked.slice(30))
    expect(reads()[1]).toEqual([recent,'POST',{addresses:ranked.slice(30)}])
    expect(w.text()).not.toContain(address(35))
    await w.get('input[type=checkbox]').setValue(true)
    await settle()
    await click(w,'下一页')
    expect(recipients(w)).toEqual([...ranked.slice(30),address(35)])
    expect(w.text()).toContain('暂无来信')
  })

  it('intersects favorites, group and case-insensitive search before fetching and resets the page',async()=>{
    const w = await setup()
    await click(w,'下一页')
    await click(w,'我的收藏')
    const favorites = ranked.filter(a=>accounts.some(r=>r.address===a && r.starred))
    expect(recipients(w)).toEqual(favorites)
    await w.get('[aria-label="邮箱分组"]').setValue('研发')
    await settle()
    const grouped = favorites.filter(a=>accounts.some(r=>r.address===a && r.groupName==='研发'))
    expect(recipients(w)).toEqual(grouped)
    expect(reads().at(-1)).toEqual([recent,'POST',{addresses:grouped}])
    await w.get('[aria-label="搜索收件邮箱"]').setValue(' BOX-12@ ')
    await settle()
    expect(recipients(w)).toEqual([address(12)])
    expect(reads().at(-1)).toEqual([recent,'POST',{addresses:[address(12)]}])
  })

  it('falls back to per-page time sorting when activity is unavailable',async()=>{
    const w = await setup(activity)
    const active = accounts.filter(row=>row.state==='active').map(row=>row.address).reverse()
    expect(w.get('.scope').text()).toContain('按本页来信时间排序')
    expect(reads()).toEqual([[recent,'POST',{addresses:active.slice(0,30)}]])
    expect(recipients(w)).toEqual(ranked.filter(a=>active.slice(0,30).includes(a)))
    await click(w,'下一页')
    expect(recipients(w)).toEqual(ranked.filter(a=>active.slice(30).includes(a)))
    expect(reads()[1]).toEqual([recent,'POST',{addresses:active.slice(30)}])
  })

  it('opens a normal message or its mailbox but masks protected and authentication summaries',async()=>{
    const w = await setup()
    const rows = w.findAll('.mail:not(.headings)')
    expect(rows[0].get('.summary').text()).toContain('会议纪要')
    await rows[0].get('.summary').trigger('click')
    await rows[0].get('.recipient').trigger('click')
    for (const row of rows.slice(1,3)) {
      expect(row.find('.summary').exists()).toBe(false)
      expect(row.get('.muted').text()).toBe('内容已保护')
      await row.get('.muted').trigger('click')
    }
    expect(w.html()).not.toMatch(/保密主题|隐藏发件人|登录验证码/)
    expect(w.html()).not.toContain(messageId(1))
    expect(w.emitted('inbox')).toEqual([[ranked[0],messageId(0)],[ranked[0]]])
  })

  it.each([directory,activity,recent])('emits expiry on HTTP 401 from %s without additional reads',async path=>{
    const w = await setup(path,401)
    expect(w.emitted('expired')).toHaveLength(1)
    expect(reads()).toHaveLength(path===recent?1:0)
    expect(recipients(w)).toEqual([])
  })

  it('does not downgrade a forbidden activity request to a page of mail',async()=>{
    const w = await setup(activity,403)
    expect(w.get('[role=alert]').text()).toContain('模拟请求失败')
    expect(reads()).toHaveLength(0)
    expect(w.emitted('expired')).toBeUndefined()
  })
})
