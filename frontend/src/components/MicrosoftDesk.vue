<script setup lang="ts">
import { computed, ref, watch, nextTick, onBeforeUnmount, shallowRef } from 'vue'
import { api, ApiFailure } from '../api'
import { safeSummary, when, type Summary } from './readerData'
type Entry = {
  id:string; email:string; recoveryConfigured:boolean; createdAt:number; updatedAt:number
  starred:boolean; archived:boolean; groupName:string|null; connection:'connected'|'reauth'|'unlinked'
}
type Listing = {items:Entry[], groups:string[], graph?:{configured:boolean}}
type Preview = {status:'ok'|'empty'|'unlinked'|'reauth'|'unavailable'|'throttled'; latest:Summary|null}
type Response = {items: (Preview & {id:string})[]}
type Action = 'star'|'unstar'|'archive'|'restore'|'group'
const props=defineProps<{refreshKey:number;owner:boolean;recentOnly?:boolean}>()
const emit=defineEmits<{expired:[];settings:[];connect:[id:string];disconnect:[id:string];inbox:[id:string,email:string]}>()
const rows=shallowRef<Entry[]>([]), groups=ref<string[]>([]), selected=ref<string[]>([])
const configured=ref<boolean|null>(null)
const search=ref(''), view=ref('active'), category=ref(''), page=ref(1)
const busy=ref(false), saving=ref(false), error=ref(''), notice=ref(''), synced=ref('')
const groupInput=ref(''), modal=ref<HTMLDialogElement>(), target=ref<string[]>([])
const tabs=computed(()=>props.recentOnly?[['active','全部'],['stars','星标']]:[['active','全部'],['stars','星标'],['archive','已归档']])
const date=(value:number)=>new Date(value).toLocaleString('zh-CN',{year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hour12:false})
const connectedAccounts=computed(()=>rows.value.filter(r=>!r.archived&&r.connection==='connected'))
const linkedOnly=computed(()=>!!props.recentOnly&&!!configured.value&&connectedAccounts.value.length>0)
const accounts=computed(()=>linkedOnly.value?connectedAccounts.value:rows.value)
const filtered=computed(()=>accounts.value.filter(r=>
    (view.value==='archive'?r.archived:!r.archived&&(view.value!=='stars'||r.starred))
    &&(!category.value||(category.value==='-'?!r.groupName:r.groupName===category.value.slice(1)))
    &&r.email.toLowerCase().includes(search.value.trim().toLowerCase())))
const pages=computed(()=>Math.max(1,Math.ceil(filtered.value.length/50)))
const items=computed(()=>filtered.value.slice((page.value-1)*50,page.value*50))
const locked=computed(()=>busy.value||saving.value)
const showMail=computed(()=>!!configured.value && view.value!=='archive')
const previews=shallowRef(new Map<string,Preview>())
const visible=computed(()=>{
  const list=items.value.map(entry=>{
    const preview=previews.value.get(entry.id)
    const status=preview?.status || (entry.connection==='connected'?'loading':entry.connection || 'unlinked')
    return {...entry,status,latest:preview?.latest,connected:status!=='unlinked'&&status!=='reauth'}
  })
  if(linkedOnly.value)list.sort((a,b)=>(b.latest?.receivedAt||0)-(a.latest?.receivedAt||0))
  return list
})
watch(()=>props.recentOnly,()=>{view.value='active';page.value=1;selected.value=[]})
watch([view,category,search],()=>{page.value=1;selected.value=[]})
watch(page,()=>selected.value=[])
let seq=0, disposed=false
let generation=0, running=0, queue:string[][]=[]
let timer:number|undefined
function invalidate(){
  generation++
  clearTimeout(timer)
  queue=[]
  previews.value=new Map()
}
function expire(){
  seq++
  invalidate()
  rows.value=[];groups.value=[];selected.value=[];configured.value=null;busy.value=false;synced.value=''
  if(modal.value?.open)modal.value.close()
  emit('expired')
}
onBeforeUnmount(()=>{disposed=true;seq++;invalidate()})

const unavailable:Preview={status:'unavailable', latest:null}
function safePreview(item:Preview|undefined):Preview {
  if(!item)return unavailable
  if(item.status!=='ok')return {status:item.status,latest:null}
  if(!item.latest)return unavailable
  return {status:'ok',latest:safeSummary(item.latest)}
}
async function fetchBatch(ids:string[],version:number) {
  try {
    const result=await api<Response>('/console/microsoft/recent','POST',{ids})
    if(version!==generation)return
    const byId=new Map(result.items.map(r=>[r.id,r]))
    const updated=new Map(previews.value)
    for(const id of ids)updated.set(id,safePreview(byId.get(id)))
    previews.value=updated
  }catch(e){
    if(version!==generation)return
    if(e instanceof ApiFailure&&e.status===401){expire();return}
    const failed:Preview=e instanceof ApiFailure&&e.status===429?{status:'throttled',latest:null}:unavailable
    const updated=new Map(previews.value)
    for(const id of ids)updated.set(id,failed)
    previews.value=updated
  }
}
function pump(){
  // Keep stale requests in the concurrency count until they actually finish.
  while(!disposed && running<2 && queue.length){
    running++
    void fetchBatch(queue.shift()!,generation).finally(()=>{running--;pump()})
  }
}
function retry(id:string){
  if(locked.value || !previews.value.has(id))return
  const copy=new Map(previews.value)
  copy.delete(id)
  previews.value=copy
  queue.push([id])
  pump()
}
const eligible=computed(()=>!busy.value&&showMail.value
  ?items.value.filter(entry=>entry.connection==='connected'&&!entry.archived).map(entry=>entry.id).join('\n'):'')
watch(eligible,key=>{
  const previous=previews.value
  invalidate()
  if(!key)return
  const retained=new Map<string,Preview>()
  const ids=key.split('\n').filter(id=>{
    const known=previous.get(id)
    if(!known)return true
    retained.set(id,known)
    return false
  })
  previews.value=retained
  if(!ids.length)return
  timer=window.setTimeout(()=>{
    for(let i=0;i<ids.length;i+=10)queue.push(ids.slice(i,i+10))
    pump()
  },220)
})
async function load(){
  const n=++seq
  invalidate()
  busy.value=true;error.value='';selected.value=[]
  try{
    const result=await api<Listing>('/console/microsoft')
    if(n!==seq)return
    rows.value=result.items;groups.value=result.groups
    configured.value=result.graph?.configured===true
    if(category.value.startsWith('g')&&!groups.value.includes(category.value.slice(1)))category.value=''
    page.value=Math.min(page.value,pages.value)
    synced.value=new Date().toLocaleTimeString('zh-CN',{hour12:false})
  }catch(e){
    if(n!==seq)return
    rows.value=[];groups.value=[];synced.value='';configured.value=null
    if(e instanceof ApiFailure&&e.status===401)expire()
    else error.value=e instanceof Error?e.message:'暂时无法获取微软邮箱。'
  }finally{if(n===seq)busy.value=false}
}
watch([()=>props.refreshKey,()=>props.owner],()=>{if(!saving.value)void load()},{immediate:true})
async function update(action:Action,ids=selected.value,group?:string){
  if(!ids.length||locked.value)return
  error.value='';notice.value='';saving.value=true
  try{
    await api('/console/microsoft/organize','POST',{action,ids:[...ids],group})
    if(disposed)return
    if(modal.value?.open)modal.value.close()
    notice.value='已更新 '+ids.length+' 个账号'
    await load()
  }catch(e){
    if(disposed)return
    if(modal.value?.open)modal.value.close()
    if(e instanceof ApiFailure&&e.status===401)expire()
    else error.value=e instanceof Error?e.message:'目录更新失败，请刷新后重试。'
  }finally{saving.value=false}
}
async function pick(ids:string[],name=''){
  groupInput.value=name;target.value=[...ids];await nextTick();modal.value?.showModal()
}
async function copy(values:string[]){
  try{await navigator.clipboard.writeText(values.join('\n'));notice.value='已复制 '+values.length+' 个地址'}catch{error.value='请选中邮箱地址手动复制。'}
}
function toggle(){
  selected.value=selected.value.length===items.value.length?[]:items.value.map(r=>r.id)
}
</script>

<template>
  <section class="panel ms-desk" :aria-busy="locked">
    <div v-if="configured===false" class="setup line" role="status">
      <span>{{ owner ? '配置微软应用后，即可连接邮箱并查看最近邮件。' : '请联系所有者配置微软应用，完成后即可连接邮箱。' }}</span>
      <button v-if="owner" :disabled="locked" @click="emit('settings')">配置微软应用</button>
    </div>
    <div class="head">
      <div class="tabs">
        <button v-for="[key,name] in tabs" :key="key" :aria-pressed="view===key" @click="view=key">{{name}}
          <span>{{accounts.filter(r=>key==='archive'?r.archived:!r.archived&&(key!=='stars'||r.starred)).length}}</span>
        </button>
      </div>
      <div class="tools">
        <input v-model="search" type="search" aria-label="搜索微软邮箱" placeholder="搜索微软邮箱地址">
        <select v-model="category" aria-label="筛选分组"><option value="">全部分组</option><option value="-">未分组</option><option v-for="g in groups" :key="g" :value="'g'+g">{{g}}</option></select>
        <button v-if="owner&&configured" class="secondary settings" :disabled="locked" @click="emit('settings')">应用设置</button>
      </div>
    </div>
    <div class="line info" v-if="!selected.length">
      <span>共 {{filtered.length}} 个账号 <span v-if="synced">· 目录更新于 {{synced}}</span></span>
      <span v-if="linkedOnly">已连接邮箱 · 本页按来信时间从新到旧排列</span>
      <span v-else-if="showMail&&!recentOnly">仅显示你已授权的邮箱来信</span>
    </div>
    <div v-else class="line bulk">
      <strong>已选 {{selected.length}}</strong>
      <button :disabled="locked" @click="pick(selected)">设置分组</button>
      <button :disabled="locked" @click="update('star')">加星</button>
      <button :disabled="locked" @click="update('unstar')">取消星标</button>
      <button :disabled="locked" @click="copy(items.filter(r=>selected.includes(r.id)).map(r=>r.email))">复制地址</button>
      <button :disabled="locked" @click="update(view==='archive'?'restore':'archive')">{{view==='archive'?'取消归档':'归档'}}</button>
      <button :disabled="locked" @click="selected=[]">取消选择</button>
    </div>
    <p v-if="recentOnly&&configured&&!linkedOnly&&!busy" class="line setup" role="status">尚未连接微软邮箱。点击邮箱旁的「连接」，授权后即可查看最近来信。</p>
    <p v-if="error" class="notice danger" role="alert">{{error}} <button class="quiet" @click="load" :disabled="locked">重试</button></p>
    <p v-else-if="notice" role="status" class="notice success">{{notice}} <button class="quiet" @click="notice=''">关闭</button></p>
    <div class="scroll">
      <table :class="{withMail:showMail}" aria-label="微软邮箱列表">
        <thead><tr>
          <th class="check"><input type="checkbox" :disabled="!items.length||locked" :indeterminate="selected.length>0&&selected.length<items.length" :checked="!!items.length&&items.length===selected.length" aria-label="选择当前页" @change="toggle"></th>
          <th class="account">微软邮箱</th>
          <th v-if="showMail" class="latest">最近邮件</th>
          <th class="details">账号资料</th>
          <th class="actions">操作</th>
        </tr></thead>
        <tbody>
          <tr v-for="r in visible" :key="r.id" :class="{picked:selected.includes(r.id)}">
            <td class="check"><input v-model="selected" type="checkbox" :value="r.id" :aria-label="'选择 '+r.email" :disabled="locked"></td>
            <td class="account"><div class="address">
              <button :aria-pressed="r.starred" :aria-label="(r.starred?'取消星标 ':'设为星标 ')+r.email" class="star" :disabled="locked" @click="update(r.starred?'unstar':'star',[r.id])">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m12 2.7 2.88 5.96 6.58 1-4.78 4.66 1.13 6.55L12 17.73l-5.81 3.14 1.13-6.55-4.78-4.66 6.58-1Z"/></svg>
              </button>
              <div>
                <span class="email">{{r.email}}</span>
                <button class="group" :title="'设置分组 '+r.email" :disabled="locked" @click="pick([r.id],r.groupName||'')">
                  <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 5h7l2 3h9v11H3Z"/></svg>
                  <span>{{r.groupName||'未分组'}}</span>
                </button>
              </div>
            </div></td>
            <td v-if="showMail" class="latest">
              <span v-if="r.latest?.protected" class="protected">内容已保护</span>
              <button v-else-if="r.latest" class="summary" :class="{unread:r.latest.unread}" :disabled="locked" @click="emit('inbox',r.id,r.email)">
                <span v-if="r.latest.unread" class="unread-dot" role="img" aria-label="未读"></span>
                <span class="subject" dir="auto">{{r.latest.subject}}</span>
                <small><span dir="auto">{{r.latest.sender||'未知发件人'}}</span><time>{{when(r.latest.receivedAt)}}</time></small>
              </button>
              <span v-else-if="r.status==='loading'">正在读取…</span>
              <span v-else-if="r.status==='unlinked'">未连接</span>
              <span v-else-if="r.status==='reauth'">授权已失效</span>
              <span v-else-if="r.status==='empty'">暂无邮件</span>
              <span v-else>{{r.status==='throttled'?'请求频繁，请稍后重试':'暂时无法读取'}}
                <button class="quiet" :disabled="locked" @click="retry(r.id)">重试</button>
              </span>
            </td>
            <td class="details">
              <span>恢复邮箱 <span :class="r.recoveryConfigured?'yes':'muted'">{{r.recoveryConfigured?'已配置':'未配置'}}</span></span>
              <time :title="'入库时间 '+date(r.createdAt)+' · 最近更新 '+date(r.updatedAt)">更新于 {{when(r.updatedAt)}}</time>
            </td>
            <td class="actions">
              <div v-if="showMail">
                <button v-if="r.connected" class="quiet" :disabled="locked" @click="emit('inbox',r.id,r.email)">收件夹</button>
                <button v-else class="quiet connect" :disabled="locked" @click="emit('connect',r.id)">{{r.status==='reauth'?'重新连接':'连接'}}</button>
                <button v-if="r.connected||r.status==='reauth'" class="quiet secondary-action" :disabled="locked" @click="emit('disconnect',r.id)">断开</button>
              </div>
              <div>
                <button class="quiet secondary-action" @click="copy([r.email])">复制</button>
                <button class="quiet secondary-action" :disabled="locked" @click="update(r.archived?'restore':'archive',[r.id])">{{r.archived?'取消归档':'归档'}}</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="!items.length&&!error" class="empty">{{busy?'正在读取微软邮箱…':'没有符合条件的账号'}}</div>
    <div v-if="pages>1" class="line pages"><button class="secondary" :disabled="page<=1" @click="page--">上一页</button>{{page}} / {{pages}}<button class="secondary" :disabled="page>=pages" @click="page++">下一页</button></div>
    <dialog ref="modal" aria-label="设置邮箱分组" @cancel="saving&&$event.preventDefault()">
      <form @submit.prevent="update('group',target,groupInput.trim())">
        <h2>设置分组</h2><p>为 {{target.length}} 个邮箱选择或新建分组。留空会取消分组。</p>
        <label>分组名称<input v-model="groupInput" list="ms-groups" maxlength="64" placeholder="选择已有分组或输入新名称" autofocus></label>
        <datalist id="ms-groups"><option v-for="g in groups" :key="g" :value="g"/></datalist>
        <div class="pages"><button class="secondary" type="button" @click="modal?.close()" :disabled="locked">取消</button><button type="submit" :disabled="locked">{{saving?'保存中…':groupInput.trim()?'保存':'取消分组'}}</button></div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.ms-desk{color:#172f48;container-type:inline-size}
.head,.tools,.tabs,.line,.address,.pages,.actions div,.summary small,.group{display:flex;align-items:center;gap:10px;flex-wrap:wrap}
.head,.line{justify-content:space-between;padding:16px 20px}
.head{border-bottom:1px solid var(--line)}
.tabs{gap:3px;background:#f0f4f7;padding:4px;border-radius:9px}
.tabs button,.bulk button,.star,.group{background:transparent;color:#536b7d;padding:6px 11px;font-size:13px;border:0}
.tabs button[aria-pressed=true]{color:#06635f;background:white;box-shadow:0 1px 4px #0048391a}
.tabs button span{margin-left:4px;font-size:12px}
.tools{min-width:0}
.tools input,.tools select,.settings{width:auto;min-width:0;min-height:36px;padding:7px 11px;font-size:13px}
.tools input{width:215px}
.tools select{max-width:162px}
.line{font-size:13px;color:#5a7082;padding:11px 20px}
.setup{margin:0;background:#eff8f7;color:#1c625d;border-bottom:1px solid #dbece9}
.setup button{font-size:13px;padding:7px 12px}
.bulk{background:#eaf7f5;justify-content:flex-start}
.bulk button{color:#06746e;background:white;border:1px solid #d1e1e5;font-weight:500}
.head button:hover,.group:hover,.bulk button:hover,.star:hover:not(:disabled){color:#05615b;background:#e1f3f0}
table{table-layout:fixed;border-collapse:collapse;width:100%}
th,td{font-size:13px;text-align:left;padding:10px 12px;border-bottom:1px solid #e8edf1}
th{background:#f6f8fa;color:#4f6576}
.check{padding-left:21px;width:44px}
.withMail th.account{width:32%}
th.details{width:192px}
th.actions{width:146px;padding-right:25px;text-align:right}
input[type=checkbox]{width:16px;height:16px;margin:0;accent-color:#06746e;vertical-align:middle}
.address{font-size:14px;align-items:flex-start;flex-wrap:nowrap;font-weight:550;gap:7px;color:#172f48}
.address>div{min-width:0}
.email{user-select:all;overflow-wrap:anywhere}
.star{padding:4px;display:flex}
.star svg{width:17px;fill:none;stroke:#90a2af;stroke-width:1.6;stroke-linejoin:round}
.star[aria-pressed=true] svg{stroke:#c28518;fill:#ffc95c}
tr.picked,tbody tr:hover{background:#f2faf9}
.group{padding:0;margin-top:2px;max-width:100%;font-size:12px;font-weight:500;gap:4px;flex-wrap:nowrap}
.group svg{width:14px;height:14px;flex:none;stroke:currentColor;fill:none;stroke-width:1.8;stroke-linejoin:round}
.group span,.summary span,.summary small span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;min-width:0}
.yes{color:#146c5f}.quiet{color:#06746e;font-size:13px;padding:3px 6px}
.latest,.details{color:#5c7083;font-size:12px}
.summary{background:none;border:none;padding:0;width:100%;text-align:left;color:#354e61;display:grid;grid-template-columns:minmax(0,1fr);row-gap:2px;align-items:center;font-weight:500;font-size:14px}
.summary:hover:not(:disabled){background:transparent;color:#06746e;text-decoration:underline}
.summary.unread{color:#172f48;font-weight:650;grid-template-columns:12px minmax(0,1fr)}
.unread-dot{height:6px;width:6px;background:#08796e;border-radius:50%}
.summary small{grid-column:1/-1;justify-content:space-between;flex-wrap:nowrap;font-weight:400;font-size:12px;color:#5c7083}
time{font-variant-numeric:tabular-nums;color:#526578}
.summary time{flex:none}
.details time{display:block;margin-top:3px;font-size:12px}
.actions div{justify-content:flex-end;gap:2px;padding-right:6px}
.actions .secondary-action{font-size:12px;color:#526578;font-weight:500}
.connect{background:#eaf6f4}
.empty{text-align:center;color:#627888;padding:42px 12px}
.pages{justify-content:flex-end}.pages button{font-size:13px}
dialog{width:min(410px,93vw);border:0;border-radius:13px;padding:25px;color:inherit}
dialog::backdrop{background:#12263d66}
dialog h2{margin:0;font-size:19px}dialog p{color:#506378}dialog .pages{margin-top:22px}
@container(max-width:920px){
  th,td{padding-inline:7px}
  th.details{width:153px}
  th.actions{width:126px;padding-right:15px}
  .check{padding-left:15px;width:36px}
  .actions div{padding-right:0}
  .tools select{max-width:118px}
  .tools input{width:166px}
  .tabs button{padding-inline:8px}
  .head{padding:14px}
  .address{gap:4px;font-size:13px}
  .summary{font-size:13px}
}
@container(max-width:740px){
  .head{padding:12px}
  .tools{width:100%;gap:6px}.tools input{flex:1}
  .line{font-size:12px;gap:6px;padding:10px 14px}
  .info>span+span{display:none}
  table,thead,tbody{display:block}
  tr{display:grid;grid-template-columns:22px minmax(0,1fr);align-items:center;border-bottom:1px solid var(--line);gap:5px;padding:11px 13px}
  th,td,.check,.withMail th.account{display:block;width:auto;padding:0;border:none;min-width:0}
  thead tr{background:#f6f8fa}thead th:nth-child(n+3){display:none}
  .check{align-self:start}
  td:not(.check){grid-column:2}
  .address{align-items:center;gap:4px}
  .address>div,td.details,td.actions{display:flex;flex-wrap:wrap;gap:3px 12px;align-items:center;justify-content:space-between}
  .address>div{flex:1}
  .group{margin:0;max-width:45%}
  .latest{padding:7px 0}
  .details time{margin:0}
  .actions div{justify-content:flex-start;gap:5px}
  .actions .quiet{font-size:13px;padding:6px}
}
@container(max-width:440px){
  .tabs{width:100%;justify-content:space-between;gap:1px}
  .tabs button{font-size:12px;padding:6px}
  .tools{display:grid;grid-template-columns:minmax(0,1fr) auto}
  .tools input{width:100%;grid-column:1/-1}
  .tools select{max-width:100%;width:100%}
  .tools select:last-child{grid-column:1/-1}
}
</style>
