import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest'
import {enableAutoUnmount, flushPromises, mount, type VueWrapper} from '@vue/test-utils'
import {api, ApiFailure} from '../src/api'
import MicrosoftDesk from '../src/components/MicrosoftDesk.vue'
import MicrosoftInbox from '../src/components/MicrosoftInbox.vue'

vi.mock('../src/api',async importOriginal=>({
  ...await importOriginal<typeof import('../src/api')>(), api:vi.fn(),
}))

const call = vi.mocked(api)
const directory = '/console/microsoft'
const recent = directory+'/recent'
const inbox = directory+'/inbox'
const organize = directory+'/organize'
const now = Date.UTC(2026,1,12,9,15)
function entry(n:number,connection='connected') {
  return {
    id:'account-'+n,email:'mail-'+n+'@example.test',connection,groupName:n%2?'项目组':null,
    starred:n%2===1,archived:false,createdAt:now-1000,updatedAt:now,recoveryConfigured:true,
  }
}
function summary(subject:string,receivedAt=now) {
  return {id:'opaque-id-value',sender:'团队事务',subject,unread:true,protected:false,receivedAt}
}
const hidden = {...summary('不可见的主题'),protected:true,sender:'不可见的发件人'}
const props = {owner:true,refreshKey:0}
const identity = {id:entry(0).id,email:entry(0).email}
const rows = (n:number)=>Array.from({length:n},(_,i)=>entry(i))
const listing = (items:ReturnType<typeof entry>[],configured=true)=>({items,groups:['项目组'],graph:{configured,redirectUri:'',clientId:'private-test-config'}})
const replies = (ids:string[],subject='业务简报')=>({items:ids.map(id=>({id,status:'ok',latest:summary(subject)}))})
const reads = ()=>call.mock.calls.filter(([path])=>path===recent)
const resolveTimers = async ()=>{
  await flushPromises()
  await vi.advanceTimersByTimeAsync(300)
  await flushPromises()
}
async function click(w:VueWrapper,label:string,selector='') {
  const button = w.findAll(selector+' button').find(b=>b.text()===label)
  expect(button).toBeDefined()
  await button!.trigger('click')
  await flushPromises()
}
enableAutoUnmount(afterEach)
beforeEach(()=>{
  vi.useFakeTimers({toFake:['setTimeout','clearTimeout']})
  HTMLDialogElement.prototype.showModal = function(){this.open=true}
  HTMLDialogElement.prototype.close = function(){this.open=false}
  call.mockReset().mockImplementation(async (path,method,body)=>{
    if(path===recent&&method==='POST')return replies((body as {ids:string[]}).ids)
    throw new Error('Unexpected API call')
  })
})
afterEach(()=>{vi.useRealTimers()})

describe('MicrosoftDesk',()=>{
  it('filters connected accounts before paging, orders recent mail within the page and keeps filters',async()=>{
    const connected=rows(51)
    call.mockResolvedValueOnce(listing([entry(55,'unlinked'),entry(56,'reauth'),...connected]))
      .mockImplementation(async (_path,_method,body)=>{
        const {ids}=body as {ids:string[]}
        return {items:ids.map(id=>({id,status:'ok',latest:summary('进度报告',now+Number(id.split('-')[1]))}))}
      })
    const w=mount(MicrosoftDesk,{props:{...props,recentOnly:true}})
    await resolveTimers()
    expect(w.findAll('tbody tr')).toHaveLength(50)
    expect(w.get('.email').text()).toBe(entry(49).email)
    expect(reads().flatMap(([, ,body])=>(body as {ids:string[]}).ids)).toEqual(connected.slice(0,50).map(a=>a.id))
    await click(w,'下一页')
    await resolveTimers()
    expect(w.get('.email').text()).toBe(entry(50).email)
    await w.get('.tabs button:last-child').trigger('click')
    await w.get('[aria-label=筛选分组]').setValue('g项目组')
    await w.get('[aria-label=搜索微软邮箱]').setValue('mail-1@')
    await resolveTimers()
    expect(w.findAll('tbody tr')).toHaveLength(1)
    expect(w.get('.email').text()).toBe(entry(1).email)
  })

  it('offers authorization instead of a blank recent view if all active accounts are disconnected',async()=>{
    call.mockResolvedValueOnce(listing([entry(0,'unlinked'),{...entry(1),archived:true}]))
    const w=mount(MicrosoftDesk,{props:{...props,recentOnly:true}})
    await resolveTimers()
    expect(w.get('.setup').text()).toContain('尚未连接')
    await click(w,'连接')
    expect(w.emitted('connect')).toEqual([[entry(0).id]])
    expect(reads()).toHaveLength(0)
  })

  it.each([true,false])('shows one setup hint, with settings only for owners (%s)',async owner=>{
    call.mockResolvedValueOnce(listing(rows(4),false))
    const w=mount(MicrosoftDesk,{props:{...props,owner}})
    await resolveTimers()
    expect(w.findAll('.setup')).toHaveLength(1)
    expect(w.findAll('tbody tr')).toHaveLength(4)
    expect(w.find('.latest,.connect').exists()).toBe(false)
    expect(w.get('.setup').find('button').exists()).toBe(owner)
    if(owner){
      await click(w,'配置微软应用')
      expect(w.emitted('settings')).toHaveLength(1)
    }
    expect(call).toHaveBeenCalledTimes(1)
    expect(w.html()).not.toContain('private-test-config')
  })

  it('fetches only connected active accounts and emits account-scoped actions',async()=>{
    const entries=[entry(0),entry(1,'unlinked'),entry(2,'reauth'),{...entry(3),archived:true}]
    call.mockResolvedValueOnce(listing(entries))
    const w=mount(MicrosoftDesk,{props})
    await resolveTimers()
    expect(reads()).toEqual([[recent,'POST',{ids:[entry(0).id]}]])
    expect(w.get('.summary').text()).toContain('业务简报')
    expect(w.get('.summary').text()).toContain('团队事务')
    expect(w.get('.summary time').text()).toBeTruthy()
    expect(w.find('[aria-label=未读]').exists()).toBe(true)
    await w.get('.summary').trigger('click')
    await click(w,'收件夹')
    await click(w,'断开','tbody tr:first-child')
    await click(w,'连接')
    await click(w,'重新连接')
    await click(w,'应用设置')
    expect(w.emitted('inbox')).toEqual([[entry(0).id,entry(0).email],[entry(0).id,entry(0).email]])
    expect(w.emitted('connect')).toEqual([[entry(1).id],[entry(2).id]])
    expect(w.emitted('disconnect')).toEqual([[entry(0).id]])
    expect(w.emitted('settings')).toHaveLength(1)
    await w.get('.tabs button:last-child').trigger('click')
    await resolveTimers()
    expect(w.find('.latest').exists()).toBe(false)
    expect(w.get('tbody').text()).toContain(entry(3).email)
    expect(reads()).toHaveLength(1)
  })

  it('discards protected metadata and permits no preview click for sensitive messages',async()=>{
    call.mockResolvedValueOnce(listing(rows(2))).mockResolvedValueOnce({items:[
      {id:entry(0).id,status:'ok',latest:hidden},
      {id:entry(1).id,status:'ok',latest:summary('一次性登录验证码')},
    ]})
    const w=mount(MicrosoftDesk,{props:{...props,owner:false}})
    await resolveTimers()
    expect(w.find('.settings').exists()).toBe(false)
    expect(w.html()).not.toMatch(/不可见|一次性登录验证码|opaque-id-value/)
    for(const cell of w.findAll('td.latest')){
      expect(cell.text()).toBe('内容已保护')
      expect(cell.find('button,time,a,.unread-dot').exists()).toBe(false)
      await cell.trigger('click')
    }
    expect(w.emitted('inbox')).toBeUndefined()
  })

  it('limits parallel batches to two and discards stale results on page change',async()=>{
    const pending: Array<(label:string)=>void>=[]
    call.mockResolvedValueOnce(listing(rows(51))).mockImplementation(async (_path,_method,body)=>{
      return new Promise(resolve=>{
        pending.push(label=>resolve(replies((body as {ids:string[]}).ids,label)))
      })
    })
    const w=mount(MicrosoftDesk,{props})
    await resolveTimers()
    expect(pending).toHaveLength(2)
    expect(reads().map(([, ,body])=>(body as {ids:string[]}).ids.length)).toEqual([10,10])
    pending[1]('首批会议')
    await flushPromises()
    expect(pending).toHaveLength(3)
    expect(w.findAll('.summary')).toHaveLength(10)
    await click(w,'下一页')
    await resolveTimers()
    expect(pending).toHaveLength(3)
    pending[0]('旧页面邮件')
    await flushPromises()
    expect(pending).toHaveLength(4)
    expect(reads().at(-1)).toEqual([recent,'POST',{ids:[entry(50).id]}])
    pending[3]('新页面邮件')
    pending[2]('旧页面邮件')
    await flushPromises()
    expect(w.get('tbody').text()).toContain('新页面邮件')
    expect(w.text()).not.toContain('旧页面邮件')
    expect(reads()).toHaveLength(4)
  })

  it('handles per-account statuses, retries one account and refreshes the directory',async()=>{
    const statuses=['empty','unlinked','reauth','unavailable','throttled']
    call.mockResolvedValueOnce(listing(rows(5))).mockResolvedValueOnce({
      items:statuses.map((status,i)=>({id:entry(i).id,status,latest:hidden})).reverse(),
    })
    const w=mount(MicrosoftDesk,{props})
    await resolveTimers()
    expect(w.html()).not.toContain('不可见')
    const texts=w.findAll('td.latest').map(cell=>cell.text())
    expect(texts.slice(0,3)).toEqual(['暂无邮件','未连接','授权已失效'])
    expect(texts[3]).toContain('暂时无法读取')
    expect(texts[4]).toContain('请求频繁')
    await click(w,'重试','tbody tr:nth-child(4)')
    expect(call).toHaveBeenLastCalledWith(recent,'POST',{ids:[entry(3).id]})
    expect(w.findAll('.summary')).toHaveLength(1)
    call.mockResolvedValueOnce(listing([entry(3,'unlinked')]))
    await w.setProps({refreshKey:1})
    await resolveTimers()
    expect(w.find('.summary').exists()).toBe(false)
    expect(w.get('td.latest').text()).toBe('未连接')
    expect(reads()).toHaveLength(2)
  })

  it('keeps search, group, selection, star and archive actions separate from mail access',async()=>{
    const accounts=listing(rows(6),false)
    call.mockResolvedValueOnce(accounts)
    const w=mount(MicrosoftDesk,{props})
    await resolveTimers()
    await w.get('[aria-label=筛选分组]').setValue('g项目组')
    await w.get('[aria-label=搜索微软邮箱]').setValue('MAIL-1')
    expect(w.findAll('tbody tr')).toHaveLength(1)
    await w.get('thead input').setValue(true)
    call.mockResolvedValueOnce({}).mockResolvedValueOnce(accounts)
    await click(w,'设置分组','.bulk')
    await w.get('dialog input').setValue('研发')
    await w.get('dialog form').trigger('submit')
    await flushPromises()
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'group',ids:[entry(1).id],group:'研发'})
    call.mockResolvedValueOnce({}).mockResolvedValueOnce(accounts)
    await w.get('tbody .star').trigger('click')
    await flushPromises()
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'unstar',ids:[entry(1).id]})
    call.mockResolvedValueOnce({}).mockResolvedValueOnce(accounts)
    await click(w,'归档','tbody')
    expect(call).toHaveBeenCalledWith(organize,'POST',{action:'archive',ids:[entry(1).id]})
    expect(reads()).toHaveLength(0)
  })

  it('clears rows and cancels queued batches after session expiry',async()=>{
    call.mockResolvedValueOnce(listing(rows(31))).mockRejectedValueOnce(new ApiFailure('AUTH_REQUIRED','expired',401))
    const w=mount(MicrosoftDesk,{props})
    await resolveTimers()
    expect(w.emitted('expired')).toHaveLength(1)
    expect(w.find('tbody tr').exists()).toBe(false)
    expect(reads()).toHaveLength(2)
  })
})

describe('MicrosoftInbox',()=>{
  it('displays only the 20 newest safe summaries, with no body, links or message actions',async()=>{
    const items=Array.from({length:22},(_,i)=>({...summary('来信 '+i,now+i),body:'不要渲染正文',webLink:'https://example.test/private'}))
    Object.assign(items[20],hidden,{receivedAt:now+20})
    items[19].subject='登录验证码'
    call.mockResolvedValueOnce({status:'ok',items})
    const w=mount(MicrosoftInbox,{props:identity})
    await flushPromises()
    expect(call).toHaveBeenCalledWith(inbox,'POST',{id:identity.id})
    expect(w.findAll('li.message')).toHaveLength(20)
    expect(w.get('li').text()).toContain('来信 21')
    expect(w.get('li time').text()).toBeTruthy()
    expect(w.findAll('li.protected').map(row=>row.text())).toEqual(['内容已保护','内容已保护'])
    expect(w.html()).not.toMatch(/登录验证码|不可见|不要渲染正文|example.test\/private|opaque-id-value/)
    expect(w.find('li button,li a,li.protected time').exists()).toBe(false)
    await click(w,'关闭')
    expect(w.emitted('close')).toHaveLength(1)
    expect(w.find('li').exists()).toBe(false)
  })

  it('drops an old account response, handles throttling, empty mail and expiry',async()=>{
    let finish!:(response:unknown)=>void
    call.mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve}))
    const w=mount(MicrosoftInbox,{props:identity})
    call.mockResolvedValueOnce({status:'throttled',items:[]})
    await w.setProps({id:entry(1).id,email:entry(1).email})
    await flushPromises()
    finish({status:'ok',items:[summary('旧账号来信')]})
    await flushPromises()
    expect(w.text()).not.toContain('旧账号来信')
    expect(w.get('[role=alert]').text()).toContain('频繁')
    call.mockResolvedValueOnce({status:'empty',items:[]})
    await click(w,'重试')
    expect(w.text()).toContain('暂无邮件')
    call.mockRejectedValueOnce(new ApiFailure('AUTH_REQUIRED','expired',401))
    await click(w,'刷新')
    expect(w.emitted('expired')).toHaveLength(1)
  })
})
